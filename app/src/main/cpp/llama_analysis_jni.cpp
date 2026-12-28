#include <jni.h>
#include <llama.h>

#include <algorithm>
#include <cstdint>
#include <exception>
#include <memory>
#include <mutex>
#include <string>
#include <vector>

namespace {

struct Runtime {
    llama_model * model = nullptr;
    llama_context * context = nullptr;
    const llama_vocab * vocab = nullptr;
    std::mutex mutex;

    ~Runtime() {
        if (context) llama_free(context);
        if (model) llama_model_free(model);
    }
};

std::once_flag backend_once;

void throwState(JNIEnv * env, const std::string & message) {
    jclass type = env->FindClass("java/lang/IllegalStateException");
    if (type) env->ThrowNew(type, message.c_str());
}

std::string toUtf8(JNIEnv * env, jstring value) {
    if (!value) return {};
    const jchar * chars = env->GetStringChars(value, nullptr);
    const jsize length = env->GetStringLength(value);
    std::string output;
    output.reserve(static_cast<size_t>(length) * 3);
    for (jsize i = 0; i < length; ++i) {
        uint32_t code = chars[i];
        if (code >= 0xD800 && code <= 0xDBFF && i + 1 < length) {
            const uint32_t low = chars[i + 1];
            if (low >= 0xDC00 && low <= 0xDFFF) {
                code = 0x10000 + ((code - 0xD800) << 10) + (low - 0xDC00);
                ++i;
            } else {
                code = 0xFFFD;
            }
        } else if (code >= 0xDC00 && code <= 0xDFFF) {
            code = 0xFFFD;
        }
        if (code <= 0x7F) {
            output.push_back(static_cast<char>(code));
        } else if (code <= 0x7FF) {
            output.push_back(static_cast<char>(0xC0 | (code >> 6)));
            output.push_back(static_cast<char>(0x80 | (code & 0x3F)));
        } else if (code <= 0xFFFF) {
            output.push_back(static_cast<char>(0xE0 | (code >> 12)));
            output.push_back(static_cast<char>(0x80 | ((code >> 6) & 0x3F)));
            output.push_back(static_cast<char>(0x80 | (code & 0x3F)));
        } else {
            output.push_back(static_cast<char>(0xF0 | (code >> 18)));
            output.push_back(static_cast<char>(0x80 | ((code >> 12) & 0x3F)));
            output.push_back(static_cast<char>(0x80 | ((code >> 6) & 0x3F)));
            output.push_back(static_cast<char>(0x80 | (code & 0x3F)));
        }
    }
    env->ReleaseStringChars(value, chars);
    return output;
}

jstring fromUtf8(JNIEnv * env, const std::string & value) {
    std::vector<jchar> utf16;
    utf16.reserve(value.size());
    for (size_t i = 0; i < value.size();) {
        const uint8_t first = static_cast<uint8_t>(value[i++]);
        uint32_t code = 0xFFFD;
        if (first < 0x80) {
            code = first;
        } else if ((first & 0xE0) == 0xC0 && i < value.size()) {
            code = ((first & 0x1F) << 6) | (static_cast<uint8_t>(value[i++]) & 0x3F);
        } else if ((first & 0xF0) == 0xE0 && i + 1 < value.size()) {
            code = ((first & 0x0F) << 12) |
                ((static_cast<uint8_t>(value[i++]) & 0x3F) << 6) |
                (static_cast<uint8_t>(value[i++]) & 0x3F);
        } else if ((first & 0xF8) == 0xF0 && i + 2 < value.size()) {
            code = ((first & 0x07) << 18) |
                ((static_cast<uint8_t>(value[i++]) & 0x3F) << 12) |
                ((static_cast<uint8_t>(value[i++]) & 0x3F) << 6) |
                (static_cast<uint8_t>(value[i++]) & 0x3F);
        }
        if (code <= 0xFFFF) {
            utf16.push_back(static_cast<jchar>(code));
        } else {
            code -= 0x10000;
            utf16.push_back(static_cast<jchar>(0xD800 + (code >> 10)));
            utf16.push_back(static_cast<jchar>(0xDC00 + (code & 0x3FF)));
        }
    }
    return env->NewString(utf16.data(), static_cast<jsize>(utf16.size()));
}

std::string makePrompt(const llama_model * model, const std::string & system, const std::string & user) {
    const llama_chat_message messages[] = {
        {"system", system.c_str()},
        {"user", user.c_str()},
    };
    const char * tmpl = llama_model_chat_template(model, nullptr);
    if (tmpl) {
        std::vector<char> buffer(32 * 1024);
        int32_t size = llama_chat_apply_template(tmpl, messages, 2, true, buffer.data(), static_cast<int32_t>(buffer.size()));
        if (size > 0) {
            if (size >= static_cast<int32_t>(buffer.size())) {
                buffer.resize(static_cast<size_t>(size) + 1);
                size = llama_chat_apply_template(tmpl, messages, 2, true, buffer.data(), static_cast<int32_t>(buffer.size()));
            }
            if (size > 0 && size < static_cast<int32_t>(buffer.size())) {
                return std::string(buffer.data(), static_cast<size_t>(size));
            }
        }
    }
    return "<|im_start|>system\n" + system + "<|im_end|>\n" +
        "<|im_start|>user\n" + user + "<|im_end|>\n<|im_start|>assistant\n";
}

bool decodePrompt(Runtime & runtime, const std::vector<llama_token> & tokens) {
    constexpr int32_t batchSize = 512;
    llama_batch batch = llama_batch_init(batchSize, 0, 1);
    if (!batch.token || !batch.pos || !batch.seq_id || !batch.logits) {
        llama_batch_free(batch);
        return false;
    }
    bool success = true;
    for (size_t offset = 0; offset < tokens.size(); offset += batchSize) {
        const int32_t count = static_cast<int32_t>(std::min<size_t>(batchSize, tokens.size() - offset));
        batch.n_tokens = count;
        for (int32_t i = 0; i < count; ++i) {
            const size_t position = offset + static_cast<size_t>(i);
            batch.token[i] = tokens[position];
            batch.pos[i] = static_cast<llama_pos>(position);
            batch.n_seq_id[i] = 1;
            batch.seq_id[i][0] = 0;
            batch.logits[i] = position + 1 == tokens.size() ? 1 : 0;
        }
        if (llama_decode(runtime.context, batch) < 0) {
            success = false;
            break;
        }
    }
    llama_batch_free(batch);
    return success;
}

} // namespace

extern "C" JNIEXPORT jstring JNICALL
Java_com_example_readalong_data_generator_NativeLlamaRuntime_nativeRuntimeInfo(
    JNIEnv * env, jobject) {
    std::call_once(backend_once, [] { llama_backend_init(); });
    const char * info = llama_print_system_info();
    return fromUtf8(env, info ? info : "llama.cpp runtime available");
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_example_readalong_data_generator_NativeLlamaRuntime_nativeLoad(
    JNIEnv * env, jobject, jstring modelPath, jint contextTokens, jint threads, jint gpuLayers) {
    try {
        std::call_once(backend_once, [] { llama_backend_init(); });
        const std::string path = toUtf8(env, modelPath);
        if (path.empty()) {
            throwState(env, "Local analysis model path is empty.");
            return 0;
        }
        auto runtime = std::make_unique<Runtime>();
        llama_model_params modelParams = llama_model_default_params();
        modelParams.n_gpu_layers = std::clamp(gpuLayers, -1, 999);
        modelParams.use_mmap = true;
        modelParams.use_mlock = false;
        runtime->model = llama_model_load_from_file(path.c_str(), modelParams);
        if (!runtime->model) {
            throwState(env, "llama.cpp could not load the verified Qwen3 model.");
            return 0;
        }
        llama_context_params contextParams = llama_context_default_params();
        contextParams.n_ctx = static_cast<uint32_t>(std::clamp(contextTokens, 512, 8192));
        contextParams.n_batch = 512;
        contextParams.n_ubatch = 512;
        contextParams.n_seq_max = 1;
        contextParams.n_threads = std::clamp(threads, 1, 8);
        contextParams.n_threads_batch = std::clamp(threads, 2, 8);
        contextParams.offload_kqv = gpuLayers != 0;
        contextParams.op_offload = gpuLayers != 0;
        runtime->context = llama_init_from_model(runtime->model, contextParams);
        if (!runtime->context) {
            throwState(env, "llama.cpp could not allocate the local analysis context.");
            return 0;
        }
        runtime->vocab = llama_model_get_vocab(runtime->model);
        if (!runtime->vocab) {
            throwState(env, "The local analysis model has no readable vocabulary.");
            return 0;
        }
        return reinterpret_cast<jlong>(runtime.release());
    } catch (const std::exception & error) {
        throwState(env, error.what());
        return 0;
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_example_readalong_data_generator_NativeLlamaRuntime_nativeGenerate(
    JNIEnv * env, jobject, jlong handle, jstring systemPrompt, jstring userPrompt, jint maxTokens) {
    auto * runtime = reinterpret_cast<Runtime *>(handle);
    if (!runtime) {
        throwState(env, "Local analysis engine is not loaded.");
        return nullptr;
    }
    std::lock_guard<std::mutex> guard(runtime->mutex);
    try {
        const std::string system = toUtf8(env, systemPrompt);
        const std::string user = toUtf8(env, userPrompt);
        const std::string prompt = makePrompt(runtime->model, system, user);
        const int32_t required = llama_tokenize(runtime->vocab, prompt.c_str(), static_cast<int32_t>(prompt.size()), nullptr, 0, true, true);
        if (required >= 0) {
            throwState(env, "Could not determine local prompt token count.");
            return nullptr;
        }
        std::vector<llama_token> tokens(static_cast<size_t>(-required));
        const int32_t tokenCount = llama_tokenize(
            runtime->vocab, prompt.c_str(), static_cast<int32_t>(prompt.size()),
            tokens.data(), static_cast<int32_t>(tokens.size()), true, true);
        if (tokenCount <= 0) {
            throwState(env, "Could not tokenize the local analysis prompt.");
            return nullptr;
        }
        tokens.resize(static_cast<size_t>(tokenCount));
        const uint32_t contextSize = llama_n_ctx(runtime->context);
        const int32_t requestedLimit = std::clamp(maxTokens, 1, 2048);
        const uint32_t availableOutput = contextSize > tokens.size() + 16
            ? contextSize - static_cast<uint32_t>(tokens.size()) - 16
            : 0;
        const int32_t outputLimit = static_cast<int32_t>(std::min<uint32_t>(
            static_cast<uint32_t>(requestedLimit), availableOutput));
        if (outputLimit < 1) {
            throwState(env, "Local analysis prompt is too large for the 4K model context. Reduce the chapter excerpt.");
            return nullptr;
        }

        llama_memory_clear(llama_get_memory(runtime->context), true);
        if (!decodePrompt(*runtime, tokens)) {
            throwState(env, "llama.cpp failed while evaluating the local analysis prompt.");
            return nullptr;
        }

        llama_sampler * sampler = llama_sampler_chain_init(llama_sampler_chain_default_params());
        if (!sampler) {
            throwState(env, "Could not initialize local text sampling.");
            return nullptr;
        }
        llama_sampler_chain_add(sampler, llama_sampler_init_top_k(20));
        llama_sampler_chain_add(sampler, llama_sampler_init_top_p(0.8f, 1));
        llama_sampler_chain_add(sampler, llama_sampler_init_temp(0.7f));
        llama_sampler_chain_add(sampler, llama_sampler_init_dist(1234));
        llama_batch batch = llama_batch_init(1, 0, 1);
        if (!batch.token || !batch.pos || !batch.seq_id || !batch.logits) {
            llama_batch_free(batch);
            llama_sampler_free(sampler);
            throwState(env, "Could not allocate the local generation batch.");
            return nullptr;
        }

        std::string output;
        output.reserve(8 * 1024);
        bool success = true;
        for (int32_t step = 0; step < outputLimit; ++step) {
            const llama_token token = llama_sampler_sample(sampler, runtime->context, -1);
            if (llama_vocab_is_eog(runtime->vocab, token)) break;
            llama_sampler_accept(sampler, token);
            char piece[4096];
            const int32_t pieceSize = llama_token_to_piece(runtime->vocab, token, piece, sizeof(piece), 0, true);
            if (pieceSize > 0) output.append(piece, static_cast<size_t>(pieceSize));

            batch.n_tokens = 1;
            batch.token[0] = token;
            batch.pos[0] = static_cast<llama_pos>(tokens.size() + static_cast<size_t>(step));
            batch.n_seq_id[0] = 1;
            batch.seq_id[0][0] = 0;
            batch.logits[0] = 1;
            if (llama_decode(runtime->context, batch) < 0) {
                success = false;
                break;
            }
        }
        llama_batch_free(batch);
        llama_sampler_free(sampler);
        if (!success) {
            throwState(env, "llama.cpp failed while generating local analysis output.");
            return nullptr;
        }
        return fromUtf8(env, output);
    } catch (const std::exception & error) {
        throwState(env, error.what());
        return nullptr;
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_example_readalong_data_generator_NativeLlamaRuntime_nativeRelease(
    JNIEnv *, jobject, jlong handle) {
    auto * runtime = reinterpret_cast<Runtime *>(handle);
    delete runtime;
}
