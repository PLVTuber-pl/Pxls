package space.pxls.filter;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Turns a name or a word into the plain lower-case letter forms the word filter matches
 * against. A line-by-line port of plvtuber-login's src/names/normalize.ts: both must give
 * the same answers (WordRules.selfTest checks the shared cases).
 *
 * What it undoes: case, diacritics (ż → z, ł → l), full-width and "fancy" Unicode letters
 * (NFKC), Cyrillic/Greek look-alikes, leetspeak (n1gg3r), and separators (n_i_g).
 */
public final class WordNormalizer {
    private WordNormalizer() {}

    /** Characters that stand for letters. `1` and `|` read as both i and l. */
    private static final Map<String, String> LEET = Map.ofEntries(
        Map.entry("0", "o"), Map.entry("3", "e"), Map.entry("4", "a"), Map.entry("5", "s"), Map.entry("6", "g"),
        Map.entry("7", "t"), Map.entry("8", "b"), Map.entry("9", "g"), Map.entry("2", "z"),
        Map.entry("@", "a"), Map.entry("$", "s"), Map.entry("!", "i"), Map.entry("+", "t"), Map.entry("€", "e"),
        Map.entry("£", "l"), Map.entry("¥", "y")
    );
    private static final Map<String, List<String>> AMBIGUOUS = Map.of("1", List.of("i", "l"), "|", List.of("i", "l"));

    /** Letters NFD does not split into base + mark, and Cyrillic/Greek letters that look Latin. */
    private static final Map<String, String> LOOKALIKES = Map.ofEntries(
        Map.entry("ł", "l"), Map.entry("đ", "d"), Map.entry("ø", "o"), Map.entry("ß", "ss"), Map.entry("æ", "ae"),
        Map.entry("œ", "oe"), Map.entry("ı", "i"), Map.entry("ŧ", "t"), Map.entry("ħ", "h"),
        Map.entry("а", "a"), Map.entry("в", "b"), Map.entry("е", "e"), Map.entry("ё", "e"), Map.entry("з", "z"),
        Map.entry("і", "i"), Map.entry("ї", "i"), Map.entry("ј", "j"), Map.entry("к", "k"), Map.entry("м", "m"),
        Map.entry("н", "h"), Map.entry("о", "o"), Map.entry("р", "p"), Map.entry("с", "c"), Map.entry("т", "t"),
        Map.entry("у", "y"), Map.entry("х", "x"), Map.entry("ѕ", "s"), Map.entry("ԁ", "d"), Map.entry("ӏ", "l"),
        Map.entry("α", "a"), Map.entry("β", "b"), Map.entry("ε", "e"), Map.entry("η", "n"), Map.entry("ι", "i"),
        Map.entry("κ", "k"), Map.entry("ν", "v"), Map.entry("ο", "o"), Map.entry("ρ", "p"), Map.entry("τ", "t"),
        Map.entry("υ", "u"), Map.entry("χ", "x"), Map.entry("ω", "w")
    );

    private static final Set<String> SYMBOL_CHARS;
    static {
        Set<String> symbols = new java.util.HashSet<>(LEET.keySet());
        symbols.addAll(AMBIGUOUS.keySet());
        SYMBOL_CHARS = Set.copyOf(symbols);
    }

    private static final Pattern MARKS = Pattern.compile("\\p{M}+");
    private static final Pattern HUMP = Pattern.compile("(\\p{Ll})(\\p{Lu})");
    private static final Pattern WORD_SEPARATORS = Pattern.compile("[^\\p{L}\\p{N}@$!+€£¥|]+");
    private static final Pattern NOT_A_TO_Z = Pattern.compile("[^a-z]");
    private static final Pattern NOT_A_TO_Z_OR_DIGIT = Pattern.compile("[^a-z0-9]");
    private static final Pattern NUMBER_TERM = Pattern.compile("^[0-9\\s_.-]+$");

    /** Each code point of a string, as strings (so surrogate pairs stay whole). */
    static List<String> codePoints(String value) {
        List<String> out = new ArrayList<>();
        value.codePoints().forEach(cp -> out.add(new String(Character.toChars(cp))));
        return out;
    }

    /** NFKC folds compatibility letters (ｎ, 𝓷, ⓝ); NFD then drops accents. */
    static String foldUnicode(String value) {
        String nfd = Normalizer.normalize(Normalizer.normalize(value, Normalizer.Form.NFKC), Normalizer.Form.NFD);
        String lower = MARKS.matcher(nfd).replaceAll("").toLowerCase(Locale.ROOT);
        StringBuilder out = new StringBuilder();
        for (String c : codePoints(lower)) out.append(LOOKALIKES.getOrDefault(c, c));
        return out.toString();
    }

    /** Splits where a person would see separate words: separators and camelCase humps. */
    static List<String> splitWords(String value) {
        String humps = HUMP.matcher(Normalizer.normalize(value, Normalizer.Form.NFKC)).replaceAll("$1 $2");
        List<String> out = new ArrayList<>();
        for (String part : WORD_SEPARATORS.split(foldUnicode(humps))) {
            if (!part.isEmpty()) out.add(part);
        }
        return out;
    }

    /** Every reading of a word, with letter symbols read as letters and everything else dropped. */
    static List<String> readings(String word) {
        List<String> forms = new ArrayList<>(List.of(""));
        for (String c : codePoints(word)) {
            List<String> options = AMBIGUOUS.containsKey(c) ? AMBIGUOUS.get(c) : List.of(LEET.getOrDefault(c, c));
            List<String> next = new ArrayList<>();
            for (String f : forms) for (String o : options) next.add(f + o);
            forms = next.size() > 8 ? new ArrayList<>(next.subList(0, 8)) : next; // a name full of 1s: the first readings suffice
        }
        LinkedHashSet<String> unique = new LinkedHashSet<>();
        for (String f : forms) unique.add(NOT_A_TO_Z.matcher(f).replaceAll(""));
        return new ArrayList<>(unique);
    }

    /** The forms of a name: whole (all words joined), each word, and digits kept for number terms. */
    public record Forms(List<String> whole, List<String> words, String digits) {}

    public static Forms forms(String name) {
        List<String> parts = splitWords(name);
        List<String> whole = readings(String.join("", parts));
        LinkedHashSet<String> words = new LinkedHashSet<>();
        for (String part : parts) words.addAll(readings(part));
        words.remove("");
        String digits = NOT_A_TO_Z_OR_DIGIT.matcher(foldUnicode(name)).replaceAll("");
        return new Forms(whole, new ArrayList<>(words), digits);
    }

    /** A rule term in the same alphabet as the forms: letters only, or digits only for number terms. */
    public static String normalizeTerm(String term) {
        String folded = foldUnicode(term.trim());
        if (NUMBER_TERM.matcher(folded).matches()) return folded.replaceAll("[^0-9]", "");
        StringBuilder out = new StringBuilder();
        for (String c : codePoints(folded)) {
            if (SYMBOL_CHARS.contains(c)) out.append(LEET.containsKey(c) ? LEET.get(c) : AMBIGUOUS.get(c).get(0));
            else out.append(c);
        }
        return NOT_A_TO_Z.matcher(out.toString()).replaceAll("");
    }

    static boolean isLetterOrDigit(String c) {
        return c.codePoints().allMatch(Character::isLetterOrDigit);
    }

}
