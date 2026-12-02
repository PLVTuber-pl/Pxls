package space.pxls.filter;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The word filter for names and chat, built from one list of terms. A port of
 * plvtuber-login's src/names/rules.ts (buildNameFilter, buildChatFilter); the rules
 * themselves come from login.plvtuber.pl (WordRules).
 *
 * Modes: `anywhere` (inside any word), `word` (whole words only), `allow` (an exception cut
 * out before checking). Categories: `slur`, `vulgar`, `other`, `impersonation`.
 * Scope (`appliesTo`): `all`, `names` or `chat`.
 */
public final class WordFilter {
    public enum Origin { CHOSEN, PLATFORM }

    public record Term(String term, String mode, String category, String appliesTo) {
        boolean forNames() {
            return !"chat".equals(appliesTo);
        }

        /** Ordinary swearing (`vulgar`) is allowed in chat; staff look-alikes only matter in names. */
        boolean forChat() {
            return !"names".equals(appliesTo) && !"impersonation".equals(category) && !"vulgar".equals(category);
        }
    }

    /** What a name check says: allowed, or the term and category that refused it. */
    public record NameVerdict(boolean allowed, String term, String category) {
        public static final NameVerdict ALLOWED = new NameVerdict(true, null, null);

        public boolean isSlur() {
            return !allowed && "slur".equals(category);
        }
    }

    public enum ChatAction { ALLOW, MASK, BLOCK }

    /** A chat message: allowed, shown with some words starred out, or blocked for a slur. */
    public record ChatVerdict(ChatAction action, String masked, List<String> terms, String term, String category) {
        static final ChatVerdict ALLOW = new ChatVerdict(ChatAction.ALLOW, null, List.of(), null, null);
    }

    private static final Map<String, Integer> SEVERITY = Map.of("slur", 0, "vulgar", 1, "other", 2, "impersonation", 3);

    private record Compiled(Term term, boolean numeric, Pattern pattern, Pattern whole) {}

    /** Each letter may repeat ("niiigger"), but a doubled letter in the term must stay doubled. */
    private static Compiled compile(Term term) {
        String plain = WordNormalizer.normalizeTerm(term.term());
        if (plain.length() < 2) return null;
        boolean numeric = plain.chars().allMatch(c -> c >= '0' && c <= '9');
        String body;
        if (numeric) {
            body = plain;
        } else {
            StringBuilder b = new StringBuilder();
            for (char c : plain.toCharArray()) b.append(c).append('+');
            body = b.toString();
        }
        return new Compiled(term, numeric, Pattern.compile(body), Pattern.compile("^" + body + "$"));
    }

    /** Checks one name or one word against a set of terms; the most serious hit wins. */
    private static final class Matcher_ {
        private final List<Compiled> allows = new ArrayList<>();
        private final List<Compiled> blocks = new ArrayList<>();

        Matcher_(List<Term> terms) {
            for (Term t : terms) {
                Compiled c = compile(t);
                if (c == null) continue;
                if ("allow".equals(t.mode())) allows.add(c);
                else blocks.add(c);
            }
            blocks.sort(Comparator.comparingInt(c -> SEVERITY.getOrDefault(c.term().category(), 2)));
        }

        private String cutAllowed(String form, boolean numeric) {
            for (Compiled a : allows) {
                if (a.numeric() == numeric) form = a.pattern().matcher(form).replaceAll(" ");
            }
            return form;
        }

        NameVerdict check(String name, Origin origin) {
            WordNormalizer.Forms forms = WordNormalizer.forms(name);
            List<String> whole = forms.whole().stream().map(f -> cutAllowed(f, false)).toList();
            List<String> words = forms.words().stream().map(f -> cutAllowed(f, false)).toList();
            String digits = cutAllowed(forms.digits(), true);
            for (Compiled c : blocks) {
                if ("impersonation".equals(c.term().category()) && origin != Origin.CHOSEN) continue;
                boolean hit;
                if (c.numeric()) {
                    hit = c.pattern().matcher(digits).find();
                } else if ("anywhere".equals(c.term().mode())) {
                    hit = whole.stream().anyMatch(f -> c.pattern().matcher(f).find());
                } else {
                    // A whole word, or the whole name when it was spelled out (c_i_p_a).
                    List<String> all = new ArrayList<>(words);
                    all.addAll(whole);
                    hit = all.stream().anyMatch(f -> {
                        for (String part : f.split(" ", -1)) if (c.whole().matcher(part).matches()) return true;
                        return false;
                    });
                }
                if (hit) return new NameVerdict(false, c.term().term(), c.term().category());
            }
            return NameVerdict.ALLOWED;
        }
    }

    private static final Pattern TOKEN = Pattern.compile("\\S+", Pattern.UNICODE_CHARACTER_CLASS);
    private static final Pattern LETTER_OR_NUMBER = Pattern.compile("[\\p{L}\\p{N}]");
    private static final Pattern WHITESPACE = Pattern.compile("\\s", Pattern.UNICODE_CHARACTER_CLASS);

    private record Token(String text, int start, int end) {}

    private final List<Term> terms;
    private final String version;
    private final Matcher_ names;
    private final Matcher_ chatWords;
    private final Matcher_ chatJoinedSlurs;

    public WordFilter(List<Term> terms, String version) {
        this.terms = List.copyOf(terms);
        this.version = version;
        this.names = new Matcher_(terms.stream().filter(Term::forNames).toList());
        List<Term> chat = terms.stream().filter(Term::forChat).toList();
        this.chatWords = new Matcher_(chat);
        this.chatJoinedSlurs = new Matcher_(chat.stream()
            .filter(t -> "allow".equals(t.mode()) || ("slur".equals(t.category()) && "anywhere".equals(t.mode())))
            .toList());
    }

    public String version() {
        return version;
    }

    public int size() {
        return terms.size();
    }

    /** Names: accounts, renames, faction names and tags. */
    public NameVerdict checkName(String name, Origin origin) {
        return names.check(name, origin);
    }

    /** The part of a word that is starred out: letters and digits, without the punctuation around them. */
    static String maskToken(String text) {
        List<String> chars = WordNormalizer.codePoints(text);
        int first = -1;
        for (int i = 0; i < chars.size(); i++) {
            if (LETTER_OR_NUMBER.matcher(chars.get(i)).matches()) { first = i; break; }
        }
        if (first < 0) return text;
        int last = chars.size() - 1;
        while (last > 0 && !LETTER_OR_NUMBER.matcher(chars.get(last)).matches()) last--;
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < chars.size(); i++) {
            String c = chars.get(i);
            out.append(i >= first && i <= last && !WHITESPACE.matcher(c).matches() ? "*" : c);
        }
        return out.toString();
    }

    /**
     * Chat: checked word by word, never as one long string (joining "zalepiasz je białymi"
     * reads as "jebi"). Across words it still catches letters typed one by one ("n i g g e r")
     * and two neighbouring words that make a slur only together ("kill yourself").
     * @mentions are skipped: names have their own check.
     */
    public ChatVerdict checkChat(String message) {
        List<Token> tokens = new ArrayList<>();
        Matcher m = TOKEN.matcher(message);
        while (m.find()) {
            if (!m.group().startsWith("@")) tokens.add(new Token(m.group(), m.start(), m.end()));
        }
        LinkedHashSet<Token> masked = new LinkedHashSet<>();
        List<String> maskedTerms = new ArrayList<>();

        for (Token token : tokens) {
            ChatVerdict blocked = consider(chatWords.check(token.text(), Origin.PLATFORM), List.of(token), masked, maskedTerms);
            if (blocked != null) return blocked;
        }

        // Letters typed one by one: runs of three or more single-letter words.
        for (int i = 0; i < tokens.size(); ) {
            int j = i;
            while (j < tokens.size() && isSingleLetter(tokens.get(j))) j++;
            if (j - i >= 3) {
                List<Token> run = tokens.subList(i, j);
                StringBuilder joined = new StringBuilder();
                for (Token t : run) joined.append(t.text());
                ChatVerdict blocked = consider(chatWords.check(joined.toString(), Origin.PLATFORM), run, masked, maskedTerms);
                if (blocked != null) return blocked;
            }
            i = Math.max(j, i + 1);
        }

        // Two neighbouring words that make a slur only together.
        for (int i = 0; i + 1 < tokens.size(); i++) {
            NameVerdict pair = chatJoinedSlurs.check(tokens.get(i).text() + tokens.get(i + 1).text(), Origin.PLATFORM);
            ChatVerdict blocked = consider(pair, List.of(), masked, maskedTerms);
            if (blocked != null) return blocked;
        }

        if (masked.isEmpty()) return ChatVerdict.ALLOW;
        List<Token> sorted = new ArrayList<>(masked);
        sorted.sort(Comparator.comparingInt(Token::start));
        StringBuilder out = new StringBuilder();
        int at = 0;
        for (Token t : sorted) {
            out.append(message, at, t.start()).append(maskToken(t.text()));
            at = t.end();
        }
        out.append(message.substring(at));
        return new ChatVerdict(ChatAction.MASK, out.toString(), List.copyOf(maskedTerms), null, null);
    }

    private static boolean isSingleLetter(Token token) {
        return WordNormalizer.forms(token.text()).whole().stream().anyMatch(f -> f.length() == 1);
    }

    private static ChatVerdict consider(NameVerdict verdict, List<Token> covers, LinkedHashSet<Token> masked, List<String> maskedTerms) {
        if (verdict.allowed()) return null;
        if ("slur".equals(verdict.category())) {
            return new ChatVerdict(ChatAction.BLOCK, null, List.of(), verdict.term(), verdict.category());
        }
        masked.addAll(covers);
        if (!maskedTerms.contains(verdict.term())) maskedTerms.add(verdict.term());
        return null;
    }
}
