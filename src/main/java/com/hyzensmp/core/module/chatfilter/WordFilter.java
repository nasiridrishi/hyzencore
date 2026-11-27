package com.hyzensmp.core.module.chatfilter;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** {@code word} whole word, {@code word*} prefix, {@code *word} suffix, {@code *word*} anywhere; spaced forms must start a word ("fish it"). */
final class WordFilter {

    private static final String SEPARATORS = "[^\\p{L}\\p{N}]{0,4}";
    private static final String START = "(?<![\\p{L}'’])";
    private static final String END = "(?![\\p{L}'’])";
    /** Digits end a spaced word too, or "c u m8" would read as one. */
    private static final String SPACED_START = "(?<![\\p{L}\\p{N}'’])";
    private static final String SPACED_END = "(?![\\p{L}\\p{N}'’])";
    private static final String PLURAL = "(?:e?s)?";

    private static final Map<Character, String> LEET = Map.ofEntries(
            Map.entry('a', "a4@"), Map.entry('b', "b8"), Map.entry('c', "c("), Map.entry('e', "e3"),
            Map.entry('g', "g96"), Map.entry('i', "i1!|"), Map.entry('l', "l1|"), Map.entry('o', "o0"),
            Map.entry('s', "s5$"), Map.entry('t', "t7+"), Map.entry('u', "uv"));

    /** NFKD never crosses scripts, so Cyrillic and Greek lookalikes are named. Same set as the AH name guard. */
    private static final Map<Character, Character> HOMOGLYPHS = Map.ofEntries(
            Map.entry('а', 'a'), Map.entry('е', 'e'), Map.entry('о', 'o'),
            Map.entry('р', 'p'), Map.entry('с', 'c'), Map.entry('х', 'x'),
            Map.entry('ѕ', 's'), Map.entry('і', 'i'), Map.entry('у', 'y'),
            Map.entry('α', 'a'), Map.entry('ο', 'o'), Map.entry('ρ', 'p'),
            Map.entry('ν', 'v'), Map.entry('ԁ', 'd'), Map.entry('һ', 'h'));

    private record Rule(String entry, Pattern tight, Pattern spaced) {
    }

    private final List<Rule> rules;
    private final Set<String> allowed;

    private WordFilter(List<Rule> rules, Set<String> allowed) {
        this.rules = rules;
        this.allowed = allowed;
    }

    static WordFilter of(List<String> words, List<String> allow, Consumer<String> warn) {
        List<Rule> rules = new ArrayList<>();
        for (String raw : words) {
            Rule rule = compile(raw);
            if (rule == null) {
                warn.accept("Chat filter word '" + raw + "' has no letters left after normalising; it blocks nothing.");
            } else {
                rules.add(rule);
            }
        }
        Set<String> allowed = new HashSet<>();
        for (String raw : allow) {
            String word = squash(clean(raw));
            if (!word.isEmpty()) {
                allowed.add(word);
            }
        }
        return new WordFilter(List.copyOf(rules), Set.copyOf(allowed));
    }

    int size() {
        return rules.size();
    }

    /** The list entry the text trips, or null when it is clean. */
    String check(String text) {
        if (rules.isEmpty() || text == null || text.isBlank()) {
            return null;
        }
        String folded = fold(text);
        for (Rule rule : rules) {
            if (hit(rule.tight(), folded, true) || hit(rule.spaced(), folded, false)) {
                return rule.entry();
            }
        }
        return null;
    }

    /** A tight hit inside an allow-listed word ("shiitake") does not count; a spaced one spans words, so it always does. */
    private boolean hit(Pattern pattern, String folded, boolean tight) {
        Matcher matcher = pattern.matcher(folded);
        while (matcher.find()) {
            if (!hasLetter(folded, matcher.start(), matcher.end())) {
                continue;
            }
            if (!tight || !allowed.contains(squash(enclosingWord(folded, matcher.start(), matcher.end())))) {
                return true;
            }
        }
        return false;
    }

    /** All-leet matches are numbers: "455 diamonds" is not "ass". */
    private static boolean hasLetter(String text, int start, int end) {
        for (int i = start; i < end; i++) {
            if (Character.isLetter(text.charAt(i))) {
                return true;
            }
        }
        return false;
    }

    private static String enclosingWord(String text, int start, int end) {
        while (start > 0 && Character.isLetterOrDigit(text.charAt(start - 1))) {
            start--;
        }
        while (end < text.length() && Character.isLetterOrDigit(text.charAt(end))) {
            end++;
        }
        return text.substring(start, end);
    }

    private static Rule compile(String raw) {
        String entry = raw.trim().toLowerCase(Locale.ROOT);
        boolean anyStart = entry.startsWith("*");
        boolean anyEnd = entry.length() > 1 && entry.endsWith("*");
        String core = clean(entry);
        if (core.isEmpty()) {
            return null;
        }
        StringBuilder tight = new StringBuilder();
        StringBuilder spaced = new StringBuilder();
        for (int i = 0; i < core.length(); i++) {
            tight.append(letterClass(core.charAt(i), i == 0, false));
            spaced.append(i == 0 ? "" : SEPARATORS).append(letterClass(core.charAt(i), i == 0, true));
        }
        boolean whole = !anyStart && !anyEnd;
        String tail = whole ? PLURAL + END : "";
        Pattern tightPattern = Pattern.compile((anyStart ? "" : START) + tight + (anyEnd ? "" : tail));
        Pattern spacedPattern = Pattern.compile(SPACED_START + spaced + (whole ? PLURAL : "") + SPACED_END);
        return new Rule(raw.trim(), tightPattern, spacedPattern);
    }

    /** Spaced out, a digit is a number ("a 5s cooldown", "as $5"), and a word never starts with "(" ("(um"). */
    private static String letterClass(char letter, boolean first, boolean spaced) {
        String forms = LEET.getOrDefault(letter, String.valueOf(letter));
        StringBuilder out = new StringBuilder("[");
        for (int i = 0; i < forms.length(); i++) {
            char form = forms.charAt(i);
            if (form != letter && ((spaced && Character.isDigit(form)) || (first && form == '('))) {
                continue;
            }
            if (!Character.isLetterOrDigit(form)) {
                out.append('\\');
            }
            out.append(form);
        }
        return out.append("]+").toString();
    }

    /** Runs are cut to two, not one: "ass" must keep its ss or it folds onto "as". */
    static String fold(String raw) {
        String text = Normalizer.normalize(raw, Normalizer.Form.NFKD).toLowerCase(Locale.ROOT);
        StringBuilder out = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char current = HOMOGLYPHS.getOrDefault(text.charAt(i), text.charAt(i));
            int type = Character.getType(current);
            if (type == Character.NON_SPACING_MARK || type == Character.FORMAT) {
                continue;
            }
            int length = out.length();
            if (length >= 2 && out.charAt(length - 1) == current && out.charAt(length - 2) == current) {
                continue;
            }
            out.append(current);
        }
        return out.toString();
    }

    /** Letters and digits only, after folding. */
    private static String clean(String raw) {
        String folded = fold(raw);
        StringBuilder out = new StringBuilder(folded.length());
        for (int i = 0; i < folded.length(); i++) {
            if (Character.isLetterOrDigit(folded.charAt(i))) {
                out.append(folded.charAt(i));
            }
        }
        return out.toString();
    }

    /** Every run cut to one letter, so "shiitake" and "shiiitake" compare equal. */
    private static String squash(String word) {
        StringBuilder out = new StringBuilder(word.length());
        for (int i = 0; i < word.length(); i++) {
            if (out.isEmpty() || out.charAt(out.length() - 1) != word.charAt(i)) {
                out.append(word.charAt(i));
            }
        }
        return out.toString();
    }
}
