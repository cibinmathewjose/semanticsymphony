package org.symphonykernel.ai;

/** Default formatting guidance for user-facing model answers, not intermediate results. */
public final class AnswerFormat {
    private static final String DEFAULT = "Use Markdown for the final user-facing answer unless the system instructions "
            + "explicitly require a different output format. Preserve any required response schema. "
            + "Do not wrap the entire Markdown answer in a code fence.";

    private AnswerFormat() { }

    public static String withMarkdownDefault(String systemPrompt) {
        return (systemPrompt == null || systemPrompt.isBlank()) ? DEFAULT : systemPrompt + "\n\n" + DEFAULT;
    }

    public static String markdownAnswerField(String field) {
        return "Use a Markdown string by default inside the " + field + " field, without wrapping the whole answer "
            + "in a code fence. If the system instructions explicitly prescribe another format for that answer, "
            + "follow it instead. Keep the outer JSON unchanged.";
    }
}