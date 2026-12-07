// JNI bridge: scores conversion candidates with the zenz model through llama.cpp.
#include <atomic>
#include <cstdlib>
#include <algorithm>
#include <jni.h>
#ifdef __ANDROID__
#include <android/log.h>
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "zenz", __VA_ARGS__)
#else
#include <cstdio>
#define LOGE(...) fprintf(stderr, __VA_ARGS__)
#endif
#include <cmath>
#include <string>
#include <vector>
#include "llama.h"


namespace {
struct DistStats {
    double lse;
    llama_token best;
};

struct Zenz {
    llama_model *model = nullptr;
    llama_context *ctx = nullptr;
    const llama_vocab *vocab = nullptr;
    int n_vocab = 0;
    std::atomic<int32_t> cancel_gen{0};
    int32_t active_gen = 0;
    llama_batch batch_one{};
    llama_batch batch_tree{};
    // KV reuse: tokens of the last prompt kept in sequence 0, and the distribution after it
    std::vector<llama_token> cached;
    std::vector<float> first;
    DistStats first_stats{0.0, 0};
};

constexpr llama_token END = 3;  // "</s>": what zenz emits after an output
constexpr int MAX_SEQ = 16;     // sequence 0 holds the prompt; sequences 1..15 hold up to 15 candidates

inline bool is_aborted(const Zenz &z) {
    return z.cancel_gen.load(std::memory_order_relaxed) != z.active_gen;
}

bool abort_cb(void *data) {
    return is_aborted(*static_cast<const Zenz *>(data));
}

std::vector<llama_token> tokenize(const Zenz &z, const std::string &text) {
    std::vector<llama_token> out(text.size() + 8);
    int n = llama_tokenize(z.vocab, text.data(), (int32_t) text.size(), out.data(), (int32_t) out.size(), false, false);
    if (n < 0) {
        out.resize(-n);
        n = llama_tokenize(z.vocab, text.data(), (int32_t) text.size(), out.data(), (int32_t) out.size(), false, false);
    }
    out.resize(n > 0 ? n : 0);
    return out;
}

/** Computes log-sum-exp and argmax token in one pass over logits (reused across candidates sharing a node). */
DistStats dist_stats(const float *logits, int n_vocab) {
    float mx = logits[0];
    llama_token best = 0;
    for (int i = 1; i < n_vocab; i++) {
        if (logits[i] > mx) {
            mx = logits[i];
            best = i;
        }
    }
    // expf (single precision, ~1 ulp) accumulated in double: same LSE to ~1e-7, much cheaper than exp(double)
    double sum = 0.0;
    int i = 0;
    for (; i + 4 <= n_vocab; i += 4) {
        sum += (double) expf(logits[i] - mx) + (double) expf(logits[i + 1] - mx)
             + (double) expf(logits[i + 2] - mx) + (double) expf(logits[i + 3] - mx);
    }
    for (; i < n_vocab; i++) sum += (double) expf(logits[i] - mx);
    return {(double) mx + std::log(sum), best};
}

std::string bytes(JNIEnv *env, jbyteArray a) {
    jsize n = env->GetArrayLength(a);
    std::string s((size_t) n, '\0');
    env->GetByteArrayRegion(a, 0, n, reinterpret_cast<jbyte *>(&s[0]));
    return s;
}

void clear_tree_seqs(llama_memory_t mem) {
    for (int s = 1; s < MAX_SEQ; s++) llama_memory_seq_rm(mem, s, -1, -1);
}

bool decode(Zenz &z, const std::vector<llama_token> &toks, int pos0, bool all_logits) {
    if (toks.size() > 1024) return false;
    llama_batch &b = z.batch_one;
    for (size_t i = 0; i < toks.size(); i++) {
        b.token[i] = toks[i];
        b.pos[i] = pos0 + (int) i;
        b.n_seq_id[i] = 1;
        b.seq_id[i][0] = 0;
        b.logits[i] = all_logits || i + 1 == toks.size();
    }
    b.n_tokens = (int32_t) toks.size();
    return llama_decode(z.ctx, b) == 0;
}

bool decode_one(Zenz &z, llama_token tok, int pos) {
    llama_batch &b = z.batch_one;
    b.token[0] = tok;
    b.pos[0] = pos;
    b.n_seq_id[0] = 1;
    b.seq_id[0][0] = 0;
    b.logits[0] = true;
    b.n_tokens = 1;
    return llama_decode(z.ctx, b) == 0;
}

/**
 * Puts [prompt] in sequence 0 reusing what the cache already holds: consecutive keystrokes share the
 * context and the start of the reading, and generate() + score() for one conversion share the whole
 * prompt. Afterwards z.first is the distribution of the first output token. Other sequences are cleared.
 */
bool prefill(Zenz &z, const std::vector<llama_token> &prompt) {
    llama_memory_t mem = llama_get_memory(z.ctx);
    const int np = (int) prompt.size();
    if (np == 0) return false;
    clear_tree_seqs(mem);
    size_t lcp = 0;
    while (lcp < z.cached.size() && lcp < prompt.size() && z.cached[lcp] == prompt[lcp]) lcp++;
    if (getenv("ZENZ_NOREUSE")) { lcp = 0; z.first.clear(); }
    if ((int) lcp == np && (int) z.cached.size() == np && !z.first.empty()) {
        llama_memory_seq_rm(mem, 0, np, -1);  // drop what generate() appended
        return true;
    }
    int keep = std::min((int) lcp, np - 1);    // re-decode at least one token to get its logits
    llama_memory_seq_rm(mem, 0, keep, -1);
    std::vector<llama_token> rest(prompt.begin() + keep, prompt.end());
    if (!decode(z, rest, keep, false)) {
        llama_memory_clear(mem, true); z.cached.clear(); z.first.clear();
        return false;
    }
    const float *l = llama_get_logits_ith(z.ctx, -1);
    z.first.assign(l, l + z.n_vocab);
    z.first_stats = dist_stats(z.first.data(), z.n_vocab);
    z.cached = prompt;
    return true;
}

struct TreeNode {
    llama_token tok;
    int pos;
    std::vector<int> seqs;
    int parent;
};

/**
 * Evaluates all candidates in ONE batch as a prefix tree: a token shared by several candidates
 * (same text so far) is computed once and belongs to all their sequences.
 * Leaves tree KV active in sequences 1..MAX_SEQ-1 on success so callers can reuse matched prefixes.
 */
bool eval_prefix_tree(
    Zenz &z, JNIEnv *env, jobjectArray jcands, int np,
    std::vector<TreeNode> &nodes,
    std::vector<DistStats> &node_stats,
    std::vector<float> &out
) {
    const jsize n = env->GetArrayLength(jcands);
    out.assign((size_t) n, NAN);
    std::vector<std::vector<llama_token>> cand((size_t) n);
    for (jsize i = 0; i < n; i++) {
        auto *ja = (jbyteArray) env->GetObjectArrayElement(jcands, i);
        cand[i] = tokenize(z, bytes(env, ja));
        env->DeleteLocalRef(ja);
        cand[i].push_back(END);
    }
    nodes.clear();
    std::vector<std::vector<int>> path((size_t) n);   // batch index of each fed token per candidate
    std::vector<bool> usable((size_t) n, false);
    for (jsize i = 0; i < n && i + 1 < MAX_SEQ; i++) {
        const auto &c = cand[i];
        if (np + (int) c.size() > 500) continue;
        const size_t saved_nodes = nodes.size();
        usable[i] = true;
        int parent = -1;
        for (size_t k = 0; k + 1 < c.size(); k++) {
            int found = -1;
            // children of `parent` are nodes created with that parent; search linearly (tiny)
            for (size_t q = 0; q < nodes.size(); q++) {
                if (nodes[q].parent == parent && nodes[q].tok == c[k] && nodes[q].pos == np + (int) k) {
                    found = (int) q;
                    break;
                }
            }
            if (found < 0) {
                if ((int) nodes.size() + np >= 1016) {
                    // rollback partial additions for candidate i so no orphan seq_ids remain
                    for (int prev_q : path[i]) {
                        if ((size_t) prev_q < saved_nodes) nodes[(size_t) prev_q].seqs.pop_back();
                    }
                    nodes.resize(saved_nodes);
                    path[i].clear();
                    usable[i] = false;
                    break;
                }
                nodes.push_back({c[k], np + (int) k, {}, parent});
                found = (int) nodes.size() - 1;
            }
            nodes[(size_t) found].seqs.push_back(i + 1);
            path[i].push_back(found);
            parent = found;
        }
    }
    llama_memory_t mem = llama_get_memory(z.ctx);
    for (jsize i = 0; i < n && i + 1 < MAX_SEQ; i++) {
        if (usable[i] && cand[i].size() > 1) llama_memory_seq_cp(mem, 0, i + 1, -1, -1);
    }
    llama_batch &b = z.batch_tree;
    for (size_t q = 0; q < nodes.size(); q++) {
        b.token[q] = nodes[q].tok;
        b.pos[q] = nodes[q].pos;
        b.n_seq_id[q] = (int32_t) nodes[q].seqs.size();
        for (size_t t = 0; t < nodes[q].seqs.size(); t++) b.seq_id[q][t] = nodes[q].seqs[t];
        b.logits[q] = true;
    }
    b.n_tokens = (int32_t) nodes.size();
    bool ok = nodes.empty() || llama_decode(z.ctx, b) == 0;
    if (!ok) {
        clear_tree_seqs(mem);
        return false;
    }
    node_stats.resize(nodes.size());
    std::vector<const float *> node_logits(nodes.size());
    for (size_t q = 0; q < nodes.size(); q++) {
        node_logits[q] = llama_get_logits_ith(z.ctx, (int) q);
        node_stats[q] = dist_stats(node_logits[q], z.n_vocab);
    }
    for (jsize i = 0; i < n; i++) {
        if (!usable[i] || (cand[i].size() > 1 && path[i].size() + 1 != cand[i].size())) continue;
        const auto &c = cand[i];
        double nll = z.first_stats.lse - (double) z.first[c[0]];
        for (size_t k = 0; k < path[i].size(); k++) {
            int q = path[i][k];
            const float *lq = node_logits[(size_t) q];
            nll += node_stats[(size_t) q].lse - (double) lq[c[k + 1]];
        }
        out[(size_t) i] = (float) nll;
    }
    return true;
}
}  // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_dev_flickime_engine_Zenz_nativeLoad(JNIEnv *env, jclass, jstring path, jint threads) {
    llama_backend_init();
    const char *p = env->GetStringUTFChars(path, nullptr);
    llama_model_params mp = llama_model_default_params();
    llama_model *model = llama_model_load_from_file(p, mp);
    env->ReleaseStringUTFChars(path, p);
    if (!model) { LOGE("model load failed"); return 0; }
    llama_context_params cp = llama_context_default_params();
    cp.n_ctx = 1024;  // prompt + prefix tree; KV of the medium model is ~100 MB at this size
    cp.n_batch = 1024;
    cp.n_ubatch = 1024;
    cp.n_seq_max = MAX_SEQ;
    cp.kv_unified = true;  // candidates share the prompt
    cp.n_threads = threads;
    cp.n_threads_batch = threads;
    cp.no_perf = true;
    llama_context *ctx = llama_init_from_model(model, cp);
    if (!ctx) { llama_model_free(model); return 0; }
    auto *z = new Zenz();
    z->model = model;
    z->ctx = ctx;
    z->vocab = llama_model_get_vocab(model);
    z->n_vocab = llama_vocab_n_tokens(z->vocab);
    z->batch_one = llama_batch_init(1024, 0, 1);
    z->batch_tree = llama_batch_init(1024, 0, MAX_SEQ);
    llama_set_abort_callback(ctx, abort_cb, z);
    return reinterpret_cast<jlong>(z);
}

/** Signals any in-flight llama_decode on [handle] to abort at the next graph checkpoint. */
extern "C" JNIEXPORT void JNICALL
Java_dev_flickime_engine_Zenz_nativeCancel(JNIEnv *, jclass, jlong handle) {
    auto *z = reinterpret_cast<Zenz *>(handle);
    if (z) z->cancel_gen.fetch_add(1, std::memory_order_release);
}

/**
 * Negative log-likelihood (nats) of each candidate as the output for [prompt]
 * (prompt = [ context]  katakana , UTF-8). NaN on failure or abort.
 */
extern "C" JNIEXPORT jfloatArray JNICALL
Java_dev_flickime_engine_Zenz_nativeScore(JNIEnv *env, jclass, jlong handle, jbyteArray jprompt, jobjectArray jcands) {
    auto *z = reinterpret_cast<Zenz *>(handle);
    jsize n = env->GetArrayLength(jcands);
    std::vector<float> out((size_t) n, NAN);
    if (z) {
        z->active_gen = z->cancel_gen.load(std::memory_order_acquire);
        // no BOS: the model's metadata disables it, and azooKey's llama_tokenize call adds none either
        auto prompt = tokenize(*z, bytes(env, jprompt));
        const int np = (int) prompt.size();
        if (np > 0 && np < 400 && prefill(*z, prompt)) {
            std::vector<TreeNode> nodes;
            std::vector<DistStats> node_stats;
            if (eval_prefix_tree(*z, env, jcands, np, nodes, node_stats, out)) {
                clear_tree_seqs(llama_get_memory(z->ctx));
            }
        }
    }
    jfloatArray res = env->NewFloatArray(n);
    env->SetFloatArrayRegion(res, 0, n, out.data());
    return res;
}

/**
 * Unified scoring + greedy generation: scores all [jcands] in one prefix-tree batch (writing NLLs into
 * [joutNlls]), then walks the greedy argmax path through the already-evaluated tree. When the greedy
 * output lies inside the tree (~70-80% of conversions), returns immediately with zero extra decode calls;
 * otherwise copies the matched prefix KV to sequence 0 and decodes only the divergent suffix.
 * Returns UTF-8 bytes of the greedy generation, or null on failure / abort.
 */
extern "C" JNIEXPORT jbyteArray JNICALL
Java_dev_flickime_engine_Zenz_nativeScoreAndGenerate(
    JNIEnv *env, jclass, jlong handle, jbyteArray jprompt, jobjectArray jcands, jint maxTokens, jfloatArray joutNlls
) {
    auto *z = reinterpret_cast<Zenz *>(handle);
    if (!z || !joutNlls) return nullptr;
    z->active_gen = z->cancel_gen.load(std::memory_order_acquire);
    auto prompt = tokenize(*z, bytes(env, jprompt));
    const int np = (int) prompt.size();
    if (np == 0 || np >= 400 || !prefill(*z, prompt)) return nullptr;

    std::vector<TreeNode> nodes;
    std::vector<DistStats> node_stats;
    std::vector<float> out;
    if (!eval_prefix_tree(*z, env, jcands, np, nodes, node_stats, out)) return nullptr;
    for (float v : out) if (std::isnan(v)) { clear_tree_seqs(llama_get_memory(z->ctx)); return nullptr; }

    // Walk greedy argmax path through the prefix tree while accumulating exact NLL
    std::string text;
    std::vector<llama_token> greedy_toks;
    double gen_nll = 0.0;
    int parent = -1;
    int matched_seq = -1;
    int matched_depth = 0;
    int pos = np;
    llama_token next_tok = z->first_stats.best;
    double next_nll = z->first_stats.lse - (double) z->first[next_tok];
    int step = 0;
    bool finished = false;
    bool hit_end = false;
    for (; step < maxTokens && pos < 1000; step++) {
        greedy_toks.push_back(next_tok);
        gen_nll += next_nll;
        if (next_tok == END || llama_vocab_is_eog(z->vocab, next_tok)) {
            finished = true;
            hit_end = (next_tok == END);
            break;
        }
        char buf[64];
        int nb = llama_token_to_piece(z->vocab, next_tok, buf, sizeof buf, 0, false);
        if (nb > 0) text.append(buf, (size_t) nb);
        int found = -1;
        for (size_t q = 0; q < nodes.size(); q++) {
            if (nodes[q].parent == parent && nodes[q].tok == next_tok && nodes[q].pos == pos) {
                found = (int) q;
                break;
            }
        }
        if (found >= 0) {
            parent = found;
            matched_seq = nodes[(size_t) found].seqs[0];
            matched_depth++;
            pos++;
            next_tok = node_stats[(size_t) found].best;
            next_nll = node_stats[(size_t) found].lse - (double) llama_get_logits_ith(z->ctx, found)[next_tok];
        } else {
            break;
        }
    }

    llama_memory_t mem = llama_get_memory(z->ctx);
    if (!finished && step + 1 < maxTokens && pos + 1 < 1000) {
        if (is_aborted(*z)) {
            clear_tree_seqs(mem);
            return nullptr;
        }
        if (matched_depth > 0) {
            llama_memory_seq_cp(mem, matched_seq, 0, np, np + matched_depth);
        }
        clear_tree_seqs(mem);
        if (!decode_one(*z, next_tok, pos++)) {
            llama_memory_seq_rm(mem, 0, np, -1);
            return nullptr;
        }
        step++;
        for (; step < maxTokens && pos < 1000; step++) {
            const float *l = llama_get_logits_ith(z->ctx, -1);
            DistStats st = dist_stats(l, z->n_vocab);
            llama_token best = st.best;
            greedy_toks.push_back(best);
            gen_nll += st.lse - (double) l[best];
            if (best == END || llama_vocab_is_eog(z->vocab, best)) {
                hit_end = (best == END);
                break;
            }
            char buf[64];
            int nb = llama_token_to_piece(z->vocab, best, buf, sizeof buf, 0, false);
            if (nb > 0) text.append(buf, (size_t) nb);
            if (step + 1 < maxTokens && pos + 1 < 1000) {
                if (!decode_one(*z, best, pos++)) {
                    llama_memory_seq_rm(mem, 0, np, -1);
                    return nullptr;
                }
            }
        }
        llama_memory_seq_rm(mem, 0, np, -1);
    } else {
        clear_tree_seqs(mem);
    }

    float gen_nll_f = NAN;
    if (hit_end) {
        auto retok = tokenize(*z, text);
        retok.push_back(END);
        if (retok == greedy_toks) gen_nll_f = (float) gen_nll;
    }
    const jsize n = (jsize) out.size();
    env->SetFloatArrayRegion(joutNlls, 0, n, out.data());
    if (env->GetArrayLength(joutNlls) > n) {
        env->SetFloatArrayRegion(joutNlls, n, 1, &gen_nll_f);
    }

    jbyteArray res = env->NewByteArray((jsize) text.size());
    env->SetByteArrayRegion(res, 0, (jsize) text.size(), reinterpret_cast<const jbyte *>(text.data()));
    return res;
}

/** Greedy generation of the output for [prompt]; UTF-8 bytes, empty on failure or abort. */
extern "C" JNIEXPORT jbyteArray JNICALL
Java_dev_flickime_engine_Zenz_nativeGenerate(JNIEnv *env, jclass, jlong handle, jbyteArray jprompt, jint maxTokens) {
    auto *z = reinterpret_cast<Zenz *>(handle);
    std::string text;
    if (z) {
        z->active_gen = z->cancel_gen.load(std::memory_order_acquire);
        auto prompt = tokenize(*z, bytes(env, jprompt));
        const int np = (int) prompt.size();
        int pos = np;
        if (np > 0 && np < 400 && prefill(*z, prompt)) {
            bool aborted = false;
            for (int step = 0; step < maxTokens && pos < 1000; step++) {
                llama_token best;
                if (step == 0) {
                    best = z->first_stats.best;
                } else {
                    const float *l = llama_get_logits_ith(z->ctx, -1);
                    best = 0;
                    for (int i = 1; i < z->n_vocab; i++) if (l[i] > l[best]) best = i;
                }
                if (best == END || llama_vocab_is_eog(z->vocab, best)) break;
                char buf[64];
                int n = llama_token_to_piece(z->vocab, best, buf, sizeof buf, 0, false);
                if (n > 0) text.append(buf, (size_t) n);
                if (step + 1 < maxTokens && pos + 1 < 1000) {
                    if (!decode_one(*z, best, pos++)) { aborted = true; break; }
                }
            }
            llama_memory_seq_rm(llama_get_memory(z->ctx), 0, np, -1);
            if (aborted) text.clear();
        }
    }
    jbyteArray res = env->NewByteArray((jsize) text.size());
    env->SetByteArrayRegion(res, 0, (jsize) text.size(), reinterpret_cast<const jbyte *>(text.data()));
    return res;
}

extern "C" JNIEXPORT void JNICALL
Java_dev_flickime_engine_Zenz_nativeFree(JNIEnv *, jclass, jlong handle) {
    auto *z = reinterpret_cast<Zenz *>(handle);
    if (!z) return;
    llama_batch_free(z->batch_one);
    llama_batch_free(z->batch_tree);
    llama_free(z->ctx);
    llama_model_free(z->model);
    delete z;
}
