package io.jenkins.plugins.aiprovider.policy;

import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;

/**
 * Masks secrets recognised by their shape, whether or not Jenkins holds them as credentials:
 *
 * <ol>
 * <li>private key blocks ({@code -----BEGIN … PRIVATE KEY-----}), to their last line or as far as their base64
 *     goes, as {@code [private-key]};</li>
 * <li>AWS access key IDs ({@code AKIA…}, {@code ASIA…}), as {@code [aws-access-key]};</li>
 * <li>GitHub tokens ({@code ghp_}, {@code gho_}, {@code ghu_}, {@code ghs_}, {@code ghr_}, {@code github_pat_}), as
 *     {@code [github-token]};</li>
 * <li>{@code sk-} API keys, as OpenAI and Anthropic issue, with a digit somewhere so that a word joined with dashes
 *     is left, as {@code [api-key]};</li>
 * <li>JSON Web Tokens ({@code eyJ….eyJ….…}), as {@code [jwt]};</li>
 * <li>the credentials after {@code Bearer} or {@code Basic}, with a digit somewhere, as {@code [secret]};</li>
 * <li>the value given to a key whose name ends in {@code password}, {@code passwd}, {@code pwd}, {@code secret},
 *     {@code token}, {@code apikey} or {@code accesskey} (with or without {@code _} or {@code -}), with {@code =} or
 *     {@code :}, as {@code [secret]}. Values such as {@code null}, references such as {@code ${TOKEN}}, and values
 *     already masked are left.</li>
 * </ol>
 *
 * <p>Every pattern takes time in proportion to the length of the text.</p>
 */
@Extension(ordinal = 100)
@Restricted(NoExternalUse.class)
public class TokenPatternsFilter extends AiPromptFilter {

    private record Rule(Pattern pattern, String mask) {}

    private static final String LINE_BREAK = "(?:\\s|\\\\[nr])++";

    private static final List<Rule> RULES = List.of(
            new Rule(
                    Pattern.compile("-----BEGIN ([A-Z0-9 ]{0,40})PRIVATE KEY-----"
                            + "[A-Za-z0-9+/=:,.\\s\\\\-]{0,16384}?-----END \\1PRIVATE KEY-----"),
                    "[private-key]"),
            new Rule(
                    Pattern.compile("-----BEGIN [A-Z0-9 ]{0,40}PRIVATE KEY-----(?:" + LINE_BREAK
                            + "[A-Za-z0-9+/=]{16,}+){0,256}+"),
                    "[private-key]"),
            new Rule(Pattern.compile("\\b(?:AKIA|ASIA)[0-9A-Z]{16}\\b"), "[aws-access-key]"),
            new Rule(
                    Pattern.compile("\\b(?:gh[pousr]_[A-Za-z0-9]{36,255}+|github_pat_[A-Za-z0-9_]{22,255}+)\\b"),
                    "[github-token]"),
            new Rule(Pattern.compile("\\bsk-(?=[A-Za-z_-]{0,60}+\\d)[A-Za-z0-9_-]{20,}+"), "[api-key]"),
            new Rule(Pattern.compile("\\beyJ[A-Za-z0-9_-]{8,}+\\.eyJ[A-Za-z0-9_-]{8,}+\\.[A-Za-z0-9_-]{8,}+"), "[jwt]"),
            new Rule(
                    Pattern.compile("(?i)\\b(?:bearer|basic)[ \\t]++(?=[A-Za-z._~+/-]{0,100}+\\d)"
                            + "(?<secret>[A-Za-z0-9._~+/-]{8,}+=*+)"),
                    "[secret]"),
            new Rule(
                    Pattern.compile("(?i)(?<![A-Za-z0-9])[A-Za-z0-9_.-]{0,40}?"
                            + "(?:password|passwd|pwd|secret|token|api[_-]?key|access[_-]?key)"
                            + "(?:\\\\?[\"'])?[ \\t]{0,3}+[:=][ \\t]{0,3}+(?:\\\\?[\"'])?+"
                            + "(?!\\[|\\*{3}|\\$\\{|(?:null|none|true|false|undefined)\\b)"
                            + "(?<secret>[^\\s\"'\\\\&,;]{4,}+)"),
                    "[secret]"));

    @NonNull
    @Override
    public String filter(@NonNull String text, @NonNull Context context) {
        String result = text;
        for (Rule rule : RULES) {
            result = apply(rule, result, context);
        }
        return result;
    }

    private static String apply(Rule rule, String text, Context context) {
        Matcher m = rule.pattern().matcher(text);
        if (!m.find()) {
            return text;
        }
        boolean group = rule.pattern().pattern().contains("(?<secret>");
        StringBuilder out = new StringBuilder(text.length());
        int last = 0;
        int count = 0;
        do {
            int start = group ? m.start("secret") : m.start();
            int end = group ? m.end("secret") : m.end();
            out.append(text, last, start).append(rule.mask());
            last = end;
            count++;
        } while (m.find());
        context.masked(count);
        return out.append(text, last, text.length()).toString();
    }
}
