package com.orion.emu.i18n;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Turns the app's English texts into one language. The catalog is {"English text": "translation"}; a key with {1} {2} in it is a
 * template that stands for a text with values in it ("{1} of {2} cores"), and its translation places the same numbers where the
 * language wants them. A text is looked for whole first, then as a template (its values are translated too, so a status word
 * inside stays in the language), then sentence by sentence, because the app builds some texts out of several. What nothing
 * matches stays as it is: game names, file names and numbers pass through untouched. No Android in here, so it is tested on its own.
 */
public final class Translator {
    private static final int CACHE_LIMIT = 6000;
    // {1} is a value; {1?one|few|many} is the word that agrees with the number in {1}, in the forms the language has, # standing for the number
    private static final Pattern HOLE = Pattern.compile("\\{(\\d+)(?:\\?([^}]*))?\\}");
    private static final Pattern KEY_HOLE = Pattern.compile("\\{(\\d+)\\}");
    // where one sentence of a built-up text ends and the next starts
    private static final Pattern SEAM = Pattern.compile("(?<=[.!?…])\\s+|\\s*·\\s*|\\s*\\n+\\s*|\\s+[—–]\\s+");

    private final Map<String, String> exact = new ConcurrentHashMap<>();
    private final List<Template> templates = new ArrayList<>();
    private final Map<String, String> cache = new ConcurrentHashMap<>();
    private final String stop;
    private final String language;

    private static final class Template {
        final Pattern pattern;
        final String translation;
        final int literal;
        final int[] order; // which {n} each capture group is

        Template(Pattern pattern, String translation, int literal, int[] order) {
            this.pattern = pattern;
            this.translation = translation;
            this.literal = literal;
            this.order = order;
        }
    }

    public Translator(Map<String, String> catalog) {
        this(catalog, ".", "en");
    }

    /** stop is how the language ends a sentence ("。" for Chinese and Japanese); language is its code, for how it counts. */
    public Translator(Map<String, String> catalog, String stop, String language) {
        this.stop = stop;
        this.language = language;
        for (Map.Entry<String, String> e : catalog.entrySet()) {
            String key = e.getKey(), value = e.getValue();
            if (key == null || value == null || value.isEmpty() || value.equals(key)) continue;
            add(key, value);
            // a piece of a longer text is looked up without the spaces it was joined with
            String bare = key.trim();
            if (!bare.equals(key) && !bare.isEmpty()) add(bare, value.trim());
        }
        // the most specific template wins: the one with the most fixed text
        Collections.sort(templates, (a, b) -> b.literal - a.literal);
    }

    private void add(String key, String value) {
        if (KEY_HOLE.matcher(key).find()) addTemplate(key, value);
        else exact.put(key, value);
    }

    private void addTemplate(String key, String value) {
        Matcher m = KEY_HOLE.matcher(key);
        StringBuilder regex = new StringBuilder("^");
        List<Integer> order = new ArrayList<>();
        int at = 0, literal = 0;
        while (m.find()) {
            String fixed = key.substring(at, m.start());
            if (!fixed.isEmpty()) regex.append(Pattern.quote(fixed));
            literal += fixed.trim().length();
            regex.append("(.+?)");
            order.add(Integer.parseInt(m.group(1)));
            at = m.end();
        }
        String tail = key.substring(at);
        if (!tail.isEmpty()) regex.append(Pattern.quote(tail));
        literal += tail.trim().length();
        regex.append("$");
        // "{1}" alone, or a couple of symbols around it, would match nearly everything
        if (literal < 3) return;
        int[] o = new int[order.size()];
        for (int i = 0; i < o.length; i++) o[i] = order.get(i);
        templates.add(new Template(Pattern.compile(regex.toString(), Pattern.DOTALL), value, literal, o));
    }

    public int size() {
        return exact.size() + templates.size();
    }

    public String translate(String text) {
        if (text == null || text.isEmpty()) return text;
        String known = cache.get(text);
        if (known != null) return known;
        String out = lookup(text, true);
        if (out == null) out = text;
        if (cache.size() > CACHE_LIMIT) cache.clear();
        cache.put(text, out);
        return out;
    }

    /** The translation of a whole text, or null when nothing in the catalog is it. */
    private String lookup(String text, boolean splitSentences) {
        String direct = exact.get(text);
        if (direct != null) return direct;
        String core = text.trim();
        if (core.isEmpty()) return null;
        if (core.length() != text.length()) {
            String inner = exact.get(core);
            if (inner != null) return text.substring(0, text.indexOf(core.charAt(0))) + inner + text.substring(text.lastIndexOf(core.charAt(core.length() - 1)) + 1);
        }
        // a text of several sentences is translated by sentence when that works; a template must not swallow a second sentence as a value
        String bySentences = splitSentences ? bySentence(text) : null;
        String viaTemplate = fromTemplate(text, bySentences != null);
        return viaTemplate != null ? viaTemplate : bySentences;
    }

    private String fromTemplate(String text, boolean refuseSeams) {
        for (Template t : templates) {
            Matcher m = t.pattern.matcher(text);
            if (!m.matches()) continue;
            if (refuseSeams && holdsSeam(m)) continue;
            String[] values = new String[10];
            int max = 0;
            for (int g = 0; g < t.order.length; g++) {
                int n = t.order[g];
                if (n >= values.length) continue;
                String raw = m.group(g + 1);
                values[n] = hasLetter(raw) ? translateValue(raw) : raw;
                max = Math.max(max, n);
            }
            Matcher h = HOLE.matcher(t.translation);
            StringBuffer out = new StringBuffer();
            while (h.find()) {
                int n = Integer.parseInt(h.group(1));
                String value = n < values.length ? values[n] : null;
                String put = value == null ? h.group() : h.group(2) == null ? value : agree(h.group(2), value);
                h.appendReplacement(out, Matcher.quoteReplacement(put));
            }
            h.appendTail(out);
            return out.toString();
        }
        return null;
    }

    /** The form of a word that goes with the number in value: "игра|игры|игр" with 5 is "игр". */
    private String agree(String forms, String value) {
        String[] words = forms.split("\\|", -1);
        long n;
        try {
            n = Long.parseLong(value.replaceAll("[^0-9]", ""));
        } catch (NumberFormatException e) {
            n = 2;
        }
        int at = form(n);
        return words[Math.min(at, words.length - 1)].replace("#", value);
    }

    /** Which of the language's forms a count takes (CLDR): the order is the one the language lists them in. */
    private int form(long n) {
        long ten = n % 10, hundred = n % 100;
        switch (language) {
            case "ru": case "uk": case "be":
                return ten == 1 && hundred != 11 ? 0 : ten >= 2 && ten <= 4 && (hundred < 12 || hundred > 14) ? 1 : 2;
            case "pl":
                return n == 1 ? 0 : ten >= 2 && ten <= 4 && (hundred < 12 || hundred > 14) ? 1 : 2;
            case "ar":
                return n == 0 ? 0 : n == 1 ? 1 : n == 2 ? 2 : hundred >= 3 && hundred <= 10 ? 3 : hundred >= 11 ? 4 : 5;
            case "zh": case "ja": case "ko": case "vi": case "id": case "th": case "tr_":
                return 0;
            case "fa": case "hi": case "pt":
                return n <= 1 ? 0 : 1;
            default:
                return n == 1 ? 0 : 1;
        }
    }

    private static boolean holdsSeam(Matcher m) {
        for (int g = 1; g <= m.groupCount(); g++) if (SEAM.matcher(m.group(g)).find()) return true;
        return false;
    }

    private static boolean hasLetter(String s) {
        for (int i = 0; i < s.length(); i++) if (Character.isLetter(s.charAt(i))) return true;
        return false;
    }

    /** A value inside a template: translated whole when it is a known text, else as it is. */
    private String translateValue(String raw) {
        String known = exact.get(raw);
        if (known != null) return known;
        String low = raw.length() > 1 ? Character.toUpperCase(raw.charAt(0)) + raw.substring(1) : raw;
        String capital = exact.get(low);
        if (capital != null && !Character.isUpperCase(raw.charAt(0))) return capital;
        String counted = fromTemplate(raw, false);
        return counted != null ? counted : raw;
    }

    private String bySentence(String text) {
        Matcher m = SEAM.matcher(text);
        StringBuilder out = new StringBuilder();
        int at = 0;
        boolean any = false;
        while (true) {
            boolean found = m.find();
            int end = found ? m.start() : text.length();
            String piece = text.substring(at, end);
            String t = piece.isEmpty() ? null : exact.get(piece);
            if (t == null && !piece.isEmpty()) t = pieceWithoutStop(piece);
            if (t == null && !piece.isEmpty()) t = lookup(piece, false);
            if (t != null) any = true;
            out.append(t != null ? t : piece);
            if (!found) break;
            out.append(m.group());
            at = m.end();
        }
        return any ? out.toString() : null;
    }

    /** "Delete this game." where the catalog has "Delete this game": the stop goes back after the translation, in the language's own form. */
    private String pieceWithoutStop(String piece) {
        if (piece.length() < 4) return null;
        char last = piece.charAt(piece.length() - 1);
        if (last != '.' && last != ':' && last != '!' && last != '?') return null;
        String t = lookup(piece.substring(0, piece.length() - 1), false);
        if (t == null) return null;
        if (last == '.') return t.endsWith(".") || t.endsWith(stop) ? t : t + stop;
        return t.endsWith(String.valueOf(last)) ? t : t + last;
    }
}
