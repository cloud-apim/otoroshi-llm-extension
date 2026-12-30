package com.cloud.apim.otoroshi.extensions.aigateway.providers

import otoroshi.utils.syntax.implicits.*
import play.api.libs.json.{JsArray, JsNull, JsObject, JsString, Json}


////////////////////////////////////////////////////////////////////////////////////////////////////////////////////
/////////                                    OpenAI-like Providers                                       ///////////
////////////////////////////////////////////////////////////////////////////////////////////////////////////////////

case class OpenAiLikeProviderDef(
                                  id: String,
                                  name: String,
                                  baseUrl: String,
                                  paramMappings: Map[String, String] = Map.empty,
                                  headers: Map[String, String] = Map("Authorization" -> "Bearer {api_key}"),
                                  apiKeyEnv: Option[String] = None,
                                  additionalBodyParams: JsObject = Json.obj(),
                                  supportsEmbeddings: Boolean = false,
                                  // other OpenAI-shaped endpoints the provider documents on the same base url
                                  // (`/images/generations`, `/audio/transcriptions`, `/audio/speech`, `/moderations`)
                                  supportsImages: Boolean = false,
                                  supportsSpeechToText: Boolean = false,
                                  supportsTextToSpeech: Boolean = false,
                                  supportsModeration: Boolean = false,
                                  // the provider answers without an api key, and refuses one it does not know: none is sent
                                  // when the connection has none
                                  keyOptional: Boolean = false,
                                ) {
  def json: JsObject = Json.obj(
    "id"                     -> id,
    "name"                   -> name,
    "base_url"               -> baseUrl,
    "param_mappings"         -> JsObject(paramMappings.map { case (k, v) => k -> JsString(v) }),
    "headers"                -> JsObject(headers.map { case (k, v) => k -> JsString(v) }),
    "api_key_env"            -> apiKeyEnv.map(JsString.apply).getOrElse(JsNull).asValue,
    "additional_body_params" -> additionalBodyParams,
    "supports_embeddings"    -> supportsEmbeddings,
    "supports_images"        -> supportsImages,
    "supports_speech_to_text" -> supportsSpeechToText,
    "supports_text_to_speech" -> supportsTextToSpeech,
    "supports_moderation"    -> supportsModeration,
  ) ++ (if (keyOptional) Json.obj("key_optional" -> true) else Json.obj())
}

object OpenAiLikeProviders {
  private val mct = Map("max_completion_tokens" -> "max_tokens")
  private val sarvamHeaders =  Map("api-subscription-key" -> "{api_key}")

  val all: Seq[OpenAiLikeProviderDef] = Seq(
    OpenAiLikeProviderDef("helicone",      "Helicone",         "https://ai-gateway.helicone.ai/",                           apiKeyEnv = Some("HELICONE_API_KEY")),
    OpenAiLikeProviderDef("veniceai",      "Venice AI",        "https://api.venice.ai/api/v1",                              apiKeyEnv = Some("VENICE_AI_API_KEY"), supportsEmbeddings = true, supportsImages = true, supportsSpeechToText = true, supportsTextToSpeech = true),
    OpenAiLikeProviderDef("xiaomi-mimo",   "Xiaomi Mimo",      "https://api.xiaomimimo.com/v1",         mct,                apiKeyEnv = Some("XIAOMI_MIMO_API_KEY")),
    OpenAiLikeProviderDef("synthetic",     "Synthetic",        "https://api.synthetic.new/openai/v1",   mct,                apiKeyEnv = Some("SYNTHETIC_API_KEY"), supportsEmbeddings = true),
    OpenAiLikeProviderDef("apertis",       "Apertis",          "https://api.apertis.ai/v1",             mct,                apiKeyEnv = Some("STIMA_API_KEY"), supportsEmbeddings = true, supportsSpeechToText = true, supportsTextToSpeech = true),
    OpenAiLikeProviderDef("nano-gpt",      "Nano GPT",         "https://nano-gpt.com/api/v1",           mct,                apiKeyEnv = Some("NANOGPT_API_KEY"), supportsEmbeddings = true, supportsSpeechToText = true, supportsTextToSpeech = true, supportsModeration = true),
    OpenAiLikeProviderDef("poe",           "Poe",              "https://api.poe.com/v1",                mct,                apiKeyEnv = Some("POE_API_KEY")),
    OpenAiLikeProviderDef("chutes",        "Chutes",           "https://llm.chutes.ai/v1/",             mct,                apiKeyEnv = Some("CHUTES_API_KEY")),
    OpenAiLikeProviderDef("abliteration",  "Abliteration",     "https://api.abliteration.ai/v1",                            apiKeyEnv = Some("ABLITERATION_API_KEY")),
    OpenAiLikeProviderDef("llamagate",     "LlamaGate",        "https://api.llamagate.dev/v1",          mct,                apiKeyEnv = Some("LLAMAGATE_API_KEY")),
    OpenAiLikeProviderDef("gmi",           "GMI",              "https://api.gmi-serving.com/v1",                            apiKeyEnv = Some("GMI_API_KEY")),
    OpenAiLikeProviderDef("sarvam",        "Sarvam",           "https://api.sarvam.ai/v1",              mct, sarvamHeaders, apiKeyEnv = Some("SARVAM_API_KEY")),
    OpenAiLikeProviderDef("assemblyai",    "AssemblyAI",       "https://llm-gateway.assemblyai.com/v1",                     apiKeyEnv = Some("ASSEMBLYAI_API_KEY")),
    OpenAiLikeProviderDef("minimax",       "Minimax",          "https://api.minimax.io/v1",                                 apiKeyEnv = Some("MINIMAX_API_KEY")),
    OpenAiLikeProviderDef("morph",         "Morph",            "https://api.morphllm.com/v1",           mct,                apiKeyEnv = Some("MORPH_API_KEY")),
    OpenAiLikeProviderDef("aiml",          "AI/ML API",        "https://api.aimlapi.com/v1",                                apiKeyEnv = Some("AIML_API_KEY"), supportsEmbeddings = true, supportsImages = true),
    // Arkane Cloud images are not OpenAI-shaped, they have a dedicated client (see `ArkaneCloudImageModelClient`)
    OpenAiLikeProviderDef("arkane-cloud",  "Arkane Cloud",     "https://console.arkanecloud.com/api/v2",                    apiKeyEnv = Some("ARKANE_CLOUD_API_KEY")),
    OpenAiLikeProviderDef("cerebras",      "Cerebras",         "https://api.cerebras.ai/v1",            mct,                apiKeyEnv = Some("CEREBRAS_API_KEY")),
    OpenAiLikeProviderDef("cometapi",      "CometAPI",         "https://api.cometapi.com/v1",                               apiKeyEnv = Some("COMETAPI_API_KEY"), supportsEmbeddings = true, supportsImages = true, supportsSpeechToText = true, supportsTextToSpeech = true, supportsModeration = true),
    OpenAiLikeProviderDef("compactifai",   "CompactifAI",      "https://api.compactif.ai/v1",                               apiKeyEnv = Some("COMPACTIFAI_API_KEY"), supportsSpeechToText = true),
    OpenAiLikeProviderDef("deepinfra",     "DeepInfra",        "https://api.deepinfra.com/v1/openai",   mct,                apiKeyEnv = Some("DEEPINFRA_API_KEY"), supportsEmbeddings = true, supportsImages = true, supportsSpeechToText = true, supportsTextToSpeech = true),
    OpenAiLikeProviderDef("empower",       "Empower",          "https://app.empower.dev/api/v1",                            apiKeyEnv = Some("EMPOWER_API_KEY")),
    OpenAiLikeProviderDef("featherless-ai","Featherless AI",   "https://api.featherless.ai/v1",         mct,                apiKeyEnv = Some("FEATHERLESS_AI_API_KEY"), supportsEmbeddings = true, supportsTextToSpeech = true),
    OpenAiLikeProviderDef("fireworks-ai",  "Fireworks AI",     "https://api.fireworks.ai/inference/v1", mct,                apiKeyEnv = Some("FIREWORKS_API_KEY"), supportsEmbeddings = true),
    OpenAiLikeProviderDef("friendliai",    "Friendli AI",      "https://api.friendli.ai/serverless/v1",                     apiKeyEnv = Some("FRIENDLIAI_API_KEY"), supportsSpeechToText = true),
    OpenAiLikeProviderDef("galadriel",     "Galadriel",        "https://api.galadriel.com/v1",                              apiKeyEnv = Some("GALADRIEL_API_KEY")),
    // documents `max_tokens` only and ignores the fields it does not know; its prices are in euros (`price-currencies`)
    OpenAiLikeProviderDef("hetzner",       "Hetzner",          "https://inference.hetzner.com/v1",      mct,                apiKeyEnv = Some("HETZNER_INFERENCE_TOKEN"), supportsEmbeddings = true),
    OpenAiLikeProviderDef("hyperbolic",    "Hyperbolic",       "https://api.hyperbolic.xyz/v1",                             apiKeyEnv = Some("HYPERBOLIC_API_KEY")),
    // its free models answer without an account, the others need a key
    OpenAiLikeProviderDef("kilo",          "Kilo Gateway",     "https://ai-gateway.kilo.ai/api/v1",                         apiKeyEnv = Some("KILO_API_KEY"), keyOptional = true),
    OpenAiLikeProviderDef("lambda-ai",     "Lambda AI",        "https://api.lambda.ai/v1",                                  apiKeyEnv = Some("LAMBDA_API_KEY")),
    OpenAiLikeProviderDef("meta-llama",    "Meta Llama API",   "https://api.llama.com/compat/v1",                           apiKeyEnv = Some("LLAMA_API_KEY")),
    OpenAiLikeProviderDef("nebius",        "Nebius Token Factory", "https://api.tokenfactory.nebius.com/v1", mct,          apiKeyEnv = Some("NEBIUS_API_KEY"),        supportsEmbeddings = true),
    OpenAiLikeProviderDef("novita",        "Novita AI",        "https://api.novita.ai/v3/openai",                           apiKeyEnv = Some("NOVITA_API_KEY")),
    OpenAiLikeProviderDef("nscale",        "Nscale",           "https://inference.api.nscale.com/v1",                       apiKeyEnv = Some("NSCALE_API_KEY"), supportsEmbeddings = true, supportsImages = true),
    OpenAiLikeProviderDef("nvidia-nim",    "Nvidia NIM",       "https://integrate.api.nvidia.com/v1",   mct,                apiKeyEnv = Some("NVIDIA_NIM_API_KEY"), supportsEmbeddings = true),
    OpenAiLikeProviderDef("perplexity",    "Perplexity",       "https://api.perplexity.ai",                                 apiKeyEnv = Some("PERPLEXITYAI_API_KEY")),
    OpenAiLikeProviderDef("requesty",      "Requesty",         "https://router.requesty.ai/v1",                             apiKeyEnv = Some("REQUESTY_API_KEY")),
    OpenAiLikeProviderDef("sambanova",     "SambaNova",        "https://api.sambanova.ai/v1",           mct,                apiKeyEnv = Some("SAMBANOVA_API_KEY")),
    OpenAiLikeProviderDef("sea-lion",      "SEA-LION",         "https://api.sea-lion.ai/v1",                                apiKeyEnv = Some("SEA_LION_API_KEY")),
    OpenAiLikeProviderDef("together-ai",   "Together AI",      "https://api.together.ai/v1",                               apiKeyEnv = Some("TOGETHERAI_API_KEY"), supportsEmbeddings = true, supportsImages = true, supportsSpeechToText = true, supportsTextToSpeech = true),
    OpenAiLikeProviderDef("vercel-ai-gateway", "Vercel AI Gateway", "https://ai-gateway.vercel.sh/v1",                      apiKeyEnv = Some("AI_GATEWAY_API_KEY")),
    OpenAiLikeProviderDef("zai",           "Z.AI",             "https://api.z.ai/api/paas/v4",                              apiKeyEnv = Some("ZAI_API_KEY"), supportsImages = true, supportsSpeechToText = true),
    // the inference server of ZML, hosted where you run it (`--listen`, 0.0.0.0:8000 by default): no api key of its
    // own, `max_completion_tokens` read as it is, the reasoning answered in `reasoning_content`. It also serves
    // decisions on `/systemone` (see `SystemOneProviders`). Not `llmd`: llm-d is another project
    OpenAiLikeProviderDef("zml-llmd",      "ZML LLMD",         "http://localhost:8000/v1",                                  supportsEmbeddings = true),
    // the inference servers you run yourself (see `OpenAiLikeProviders.selfHosted`), at the address each one listens on
    // by default: no api key unless you give them one, the models they were started with, the reasoning answered in
    // `reasoning_content` (vLLM, SGLang, llama.cpp). vLLM and SGLang read `max_completion_tokens`, the others document
    // `max_tokens` only. What they serve besides text is what their documentation says: vLLM transcribes with a speech
    // recognition model, llama-server speaks on `/v1/audio/speech`, LocalAI fronts image and audio backends too
    OpenAiLikeProviderDef("vllm",          "vLLM",             "http://localhost:8000/v1",                                  supportsEmbeddings = true, supportsSpeechToText = true),
    OpenAiLikeProviderDef("sglang",        "SGLang",           "http://localhost:30000/v1",                                 supportsEmbeddings = true),
    // `llama-server` listens on 127.0.0.1:9931 by default, its docker images are usually run on 8080
    OpenAiLikeProviderDef("llama-cpp",     "llama.cpp",        "http://localhost:9931/v1",              mct,                supportsEmbeddings = true, supportsTextToSpeech = true),
    OpenAiLikeProviderDef("lm-studio",     "LM Studio",        "http://localhost:1234/v1",              mct,                supportsEmbeddings = true),
    // from the host once its tcp access is enabled, `http://model-runner.docker.internal/engines/v1` from a container
    OpenAiLikeProviderDef("docker-model-runner", "Docker Model Runner", "http://localhost:12434/engines/v1", mct,          supportsEmbeddings = true),
    OpenAiLikeProviderDef("localai",       "LocalAI",          "http://localhost:8080/v1",              mct,                supportsEmbeddings = true, supportsImages = true, supportsSpeechToText = true, supportsTextToSpeech = true),
    OpenAiLikeProviderDef("openrouter",    "OpenRouter",       "https://openrouter.ai/api/v1",                              apiKeyEnv = Some("OPENROUTER_API_KEY"), additionalBodyParams = Json.obj("usage" -> Json.obj("include" -> true)), supportsEmbeddings = true),
  )
  val allIds: Set[String] = all.map(_.id).toSet
  // the servers you run yourself, which take no api key of their own and run the models they were started with
  val selfHosted: Seq[String] = Seq("vllm", "sglang", "llama-cpp", "lm-studio", "docker-model-runner", "localai")
  def json: JsArray = JsArray(all.map(_.json))
  def find(id: String): Option[OpenAiLikeProviderDef] = all.find(_.id == id)
}