package dev.braintrust;

/**
 * Model choices for tests that call providers. Keep roles separate even when they use the same
 * model, and re-record affected VCR cassettes when changing a value.
 */
public final class TestModels {
    public static final String ANTHROPIC_LITE_MODEL = "claude-haiku-4-5";
    public static final String ANTHROPIC_CACHING_MODEL = "claude-sonnet-4-5-20250929";
    public static final String ANTHROPIC_SEARCH_MODEL = "claude-sonnet-4-5-20250929";

    public static final String OPENAI_LITE_MODEL = "gpt-4o-mini";
    public static final String OPENAI_TOOL_MODEL = "gpt-4o";
    public static final String OPENAI_SEARCH_MODEL = "gpt-4o";
    public static final String OPENAI_REASONING_MODEL = "gpt-6-luna";
    public static final String OPENAI_IMAGE_MODEL = "gpt-image-2.5-flare";
    public static final String OPENAI_MODERATION_MODEL = "omni-moderation-latest";
    public static final String OPENAI_SPEECH_MODEL = "gpt-4o-mini-tts";
    public static final String OPENAI_TRANSCRIPTION_MODEL = "gpt-4o-mini-transcribe";

    public static final String GEMINI_LITE_MODEL = "gemini-3.1-flash-lite";

    // Bedrock uses region-scoped inference profile IDs, not the direct providers' model IDs.
    public static final String BEDROCK_ANTHROPIC_LITE_MODEL =
            "us.anthropic.claude-haiku-4-5-20251001-v1:0";
    public static final String BEDROCK_AMAZON_LITE_MODEL = "us.amazon.nova-lite-v1:0";

    private TestModels() {}
}
