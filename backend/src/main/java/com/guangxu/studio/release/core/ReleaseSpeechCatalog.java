package com.guangxu.studio.release.core;

import java.util.List;
import java.util.Optional;

final class ReleaseSpeechCatalog {
    static final String COSYVOICE = "cosyvoice";
    static final String QWEN_DIRECT = "qwen-direct";
    private static final String BAILIAN = "https://dashscope.aliyuncs.com/api/v1";
    private static final String BAILIAN_TTS = BAILIAN + "/services/audio/tts/SpeechSynthesizer";
    private static final String TOKEN_PLAN_TTS = "https://token-plan.maas.qianwenaiapi.com/api/v1/services/audio/tts/SpeechSynthesizer";
    private static final String QWEN_DIRECT_TTS = "https://maas.qianwenaiapi.com/api/v1/services/audio/tts/SpeechSynthesizer";
    private static final String DOUBAO_TTS = "https://openspeech.bytedance.com/api/v3/tts/unidirectional";
    private static final String DOUBAO_PLAN_TTS = "https://openspeech.bytedance.com/api/v3/plan/tts/unidirectional";
    private static final String MIMO_TTS = "https://api.xiaomimimo.com/v1/chat/completions";
    private static final String COSYVOICE_NOTES = "使用对应地域的百炼 Key 和北京工作空间 ID。口播支持语速与同步字幕。";
    private static final String QWEN_DIRECT_NOTES = "使用千问 AI 平台按量计费 Key，通过原生语音接口返回音频与字幕时间戳。";
    private static final String TIMED_CAPTIONS = "厂商时间戳";
    private static final String UNVERIFIED = "待验证";
    private static final List<Voice> DOUBAO_VOICES = List.of(new Voice("zh_female_vv_uranus_bigtts", "Vivi 2.0"),
        new Voice("zh_female_xiaohe_uranus_bigtts", "小何"), new Voice("zh_male_m191_uranus_bigtts", "云舟"),
        new Voice("zh_male_taocheng_uranus_bigtts", "小天"));

    static final List<Definition> PROVIDERS = List.of(
        new Definition(COSYVOICE, "阿里云百炼 CosyVoice", "cosyvoice-v3-flash",
            "https://{workspaceId}.cn-beijing.maas.aliyuncs.com/api/v1/services/audio/tts/SpeechSynthesizer",
            List.of(new Voice("longanyang", "明朗男声"), new Voice("longanhuan", "活力女声")),
            TIMED_CAPTIONS, COSYVOICE_NOTES, true),
        new Definition(QWEN_DIRECT, "千问 AI 平台直连", "qwen-audio-3.0-tts-plus", QWEN_DIRECT_TTS,
            List.of(new Voice("longanlufeng", "龙安鲁风"), new Voice("longanlingxin", "龙安灵心")),
            TIMED_CAPTIONS, QWEN_DIRECT_NOTES, true),
        candidate("qwen-token-plan", "千问 Token Plan", "qwen-audio-3.0-tts-plus", TOKEN_PLAN_TTS,
            List.of(new Voice("longanlingxin", "龙安灵心")), "套餐限受支持工具使用，产品后台口播请使用千问 AI 平台直连。"),
        candidate("qwen3-tts-flash", "阿里云百炼 Qwen3 TTS Flash", "qwen3-tts-flash",
            BAILIAN + "/services/aigc/multimodal-generation/generation",
            List.of(new Voice("Cherry", "Cherry"), new Voice("Serena", "Serena"), new Voice("Ethan", "Ethan"),
                new Voice("Chelsie", "Chelsie"), new Voice("Momo", "Momo"), new Voice("Vivian", "Vivian")),
            "使用百炼地域 Key，合成响应提供临时音频 URL。"),
        candidate("cosyvoice-v3.5-plus", "阿里云百炼 CosyVoice 3.5 Plus", "cosyvoice-v3.5-plus", BAILIAN_TTS,
            List.of(), "音色复刻需要单独注册音色，注册与合成模型需一致。"),
        candidate("cosyvoice-v3.5-flash", "阿里云百炼 CosyVoice 3.5 Flash", "cosyvoice-v3.5-flash", BAILIAN_TTS,
            List.of(), "需单独验证系统音色和时间戳能力。"),
        candidate("cosyvoice-v3-plus", "阿里云百炼 CosyVoice 3 Plus", "cosyvoice-v3-plus", BAILIAN_TTS,
            List.of(), "需单独验证系统音色和时间戳能力。"),
        new Definition("qwen-audio-3.1-tts-plus", "千问 Qwen-Audio 3.1 TTS Plus", "qwen-audio-3.1-tts-plus", QWEN_DIRECT_TTS,
            List.of(new Voice("yuxiaoyun_v3.1", "于小云"), new Voice("xunanchuan_v3.1", "许南川")),
            TIMED_CAPTIONS, "适合带同步字幕的商品口播。所列系统音色支持字级时间戳，待接入产品调用。", false),
        candidate("qwen-audio-3.1-tts-flash", "千问 Qwen-Audio 3.1 TTS Flash", "qwen-audio-3.1-tts-flash", QWEN_DIRECT_TTS,
            List.of(), "平台目录模型，需单独核对账号权限、可用音色和字幕时间戳。"),
        new Definition("qwen-audio-3.1-tts-next", "Qwen-Audio-3.1-TTS-Next", "qwen-audio-3.1-tts-next", QWEN_DIRECT_TTS,
            List.of(), "公开接口未提供逐字时间戳", "千问按量直连的音频生成方式，使用 text_prompt 编写台词与音色指令。"
                + "接入商品口播前需提供字幕对齐能力。", false),
        candidate("qwen-audio-3.0-tts-flash", "千问 Qwen-Audio 3.0 TTS Flash", "qwen-audio-3.0-tts-flash", QWEN_DIRECT_TTS,
            List.of(), "平台目录模型，需单独核对账号权限、可用音色和字幕时间戳。"),
        candidate("doubao-tts", "火山引擎豆包 Seed-TTS 2.0", "seed-tts-2.0", DOUBAO_TTS, DOUBAO_VOICES,
            "普通语音服务。模型资源通过请求头指定，返回流式音频分片。"),
        candidate("doubao-agent-plan-tts", "火山方舟豆包 Agent Plan", "seed-tts-2.0", DOUBAO_PLAN_TTS, DOUBAO_VOICES,
            "使用 Agent Plan 专用 Key，服务地址独立于普通语音服务。"),
        candidate("doubao-seed-tts-3.0", "火山引擎豆包 Seed-TTS 3.0", "doubao-seed-tts-3.0",
            "https://voice.cn-beijing.volces.com/api/v3/text-to-speech/{voice_id}/streaming", List.of(),
            "新协议在路径中指定音色，需要独立适配。"),
        minimax("speech-2.8-hd", "2.8 HD"), minimax("speech-2.8-turbo", "2.8 Turbo"),
        minimax("speech-2.6-hd", "2.6 HD"), minimax("speech-2.6-turbo", "2.6 Turbo"),
        minimax("speech-02-hd", "02 HD"), minimax("speech-02-turbo", "02 Turbo"),
        candidate("glm-tts", "智谱 GLM-TTS", "glm-tts", "https://open.bigmodel.cn/api/paas/v4/audio/speech",
            List.of(new Voice("tongtong", "tongtong"), new Voice("chuichui", "chuichui"),
                new Voice("xiaochen", "xiaochen"), new Voice("jam", "jam"), new Voice("kazi", "kazi"),
                new Voice("douji", "douji"), new Voice("luodo", "luodo")), "通过 HTTP 返回音频。"),
        candidate("mimo-v2.5-tts", "小米 MiMo V2.5 TTS", "mimo-v2.5-tts", MIMO_TTS,
            List.of(new Voice("mimo_default", "默认音色"), new Voice("冰糖", "冰糖"), new Voice("茉莉", "茉莉"),
                new Voice("苏打", "苏打"), new Voice("白桦", "白桦"), new Voice("Mia", "Mia"),
                new Voice("Chloe", "Chloe"), new Voice("Milo", "Milo"), new Voice("Dean", "Dean")),
            "朗读正文放在 assistant 消息，返回 Base64 音频。"),
        candidate("mimo-v2.5-tts-voicedesign", "小米 MiMo V2.5 音色设计", "mimo-v2.5-tts-voicedesign", MIMO_TTS,
            List.of(), "需适配按文字描述设计音色的参数。"),
        candidate("mimo-v2.5-tts-voiceclone", "小米 MiMo V2.5 音色复刻", "mimo-v2.5-tts-voiceclone", MIMO_TTS,
            List.of(), "需适配参考音频输入与授权校验。"),
        candidate("deepseek-tts", "DeepSeek TTS", "", "https://api.deepseek.com/v1/tools/tts",
            List.of(new Voice("stella", "海星"), new Voice("tide", "暗潮")), "专用语音接口，无 model 参数。"),
        candidate("voxcpm2", "OpenBMB VoxCPM2", "voxcpm2", "",
            List.of(), "需部署推理服务。vLLM-Omni 使用 /v1/audio/speech，Python API 使用 /tts/upload，nano-vllm 使用 /generate。"),
        candidate("cosyvoice2-local", "CosyVoice2 本地版", "FunAudioLLM/CosyVoice2-0.5B", "", List.of(),
            "本地权重，需单独部署推理服务。"),
        candidate("qwen3-tts-local", "Qwen3 TTS 本地版", "Qwen/Qwen3-TTS-12Hz-1.7B-CustomVoice", "", List.of(),
            "本地权重。预置音色、音色设计和复刻各有对应模型。"),
        candidate("glm-tts-local", "GLM-TTS 本地版", "zai-org/GLM-TTS", "", List.of(),
            "本地权重，需部署独立于智谱云端的推理服务。")
    );

    private ReleaseSpeechCatalog() {}

    static Optional<Definition> find(String id) {
        return PROVIDERS.stream().filter(provider -> provider.id().equals(id)).findFirst();
    }

    private static Definition minimax(String model, String label) {
        return candidate("minimax-" + model, "MiniMax Speech " + label, model, "https://api.minimax.cn/v1/t2a_v2",
            List.of(new Voice("female-yujie", "御姐"), new Voice("male-qn-jingying", "精英男声")),
            "使用对应地域的 Key。可返回十六进制音频，字幕时间戳与模型权限需单独联调。");
    }

    private static Definition candidate(String id, String label, String model, String endpoint, List<Voice> voices,
                                        String notes) {
        return new Definition(id, label, model, endpoint, voices, UNVERIFIED, notes, false);
    }

    record Definition(String id, String label, String model, String endpoint, List<Voice> voices, String alignment,
                      String notes, boolean implemented) {}
    record Voice(String id, String label) {}
}
