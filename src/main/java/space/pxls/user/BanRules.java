package space.pxls.user;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * PLVTuber: the rules a ban can be given for, matching the rules on the site (pxls-web
 * views/partials/info.handlebars: "Zasady płótna" 1-6 and "Zasady czatu" 1-4; the last rule of
 * each list, "moderators have the final say", is not a reason).
 *
 * Every ban reason names exactly one rule: "<label>. <details>". A reason that cites something
 * that is not a rule (e.g. painting over art, which is allowed) or two things joined by "or" let a
 * banned player tell others they were banned for something else. The ban dialogs read this list
 * from /info (CanvasInfo.banRules) and the ban endpoints check reasons with {@link #check}.
 * Server-made bans (script auto-ban, chat filter, IP ban) build their reasons with
 * {@link #reason} too.
 */
public final class BanRules {
    public record Rule(String id, String group, String label, boolean detailsRequired, String detailsHint) {}

    public static final Rule CANVAS_HATE = new Rule("canvas-1", "canvas", "Zasada nr 1: Treści nienawistne i obraźliwe", false,
        "Co i gdzie, np. symbol przy x,y");
    public static final Rule CANVAS_NSFW = new Rule("canvas-2", "canvas", "Zasada nr 2: Treści NSFW", false,
        "Co i gdzie, np. rysunek przy x,y");
    public static final Rule CANVAS_MULTI = new Rule("canvas-3", "canvas", "Zasada nr 3: Multikonta", true,
        "Powiązane konta, np. drugie konto: nick");
    public static final Rule CANVAS_BOTS = new Rule("canvas-4", "canvas", "Zasada nr 4: Boty i skrypty", false,
        "Co wskazuje na bota lub skrypt");
    public static final Rule CANVAS_ABUSE = new Rule("canvas-5", "canvas", "Zasada nr 5: Nadużywanie funkcji strony", true,
        "Której funkcji i jak, np. fałszywe zgłoszenia");
    public static final Rule CANVAS_QR = new Rule("canvas-6", "canvas", "Zasada nr 6: Kody QR", false,
        "Gdzie, np. przy x,y");
    public static final Rule CHAT_CIVILITY = new Rule("chat-1", "chat", "Czat, zasada nr 1: Nękanie, obrażanie i mowa nienawiści", false,
        "Co zostało napisane");
    public static final Rule CHAT_SPAM = new Rule("chat-2", "chat", "Czat, zasada nr 2: Spam", false,
        "Co było spamem");
    public static final Rule CHAT_LINKS = new Rule("chat-3", "chat", "Czat, zasada nr 3: Linki do stron łamiących zasady", false,
        "Jaki link");
    public static final Rule CHAT_PERSONAL = new Rule("chat-4", "chat", "Czat, zasada nr 4: Dane osobowe", false,
        "Bez powtarzania samych danych");

    public static final List<Rule> ALL = List.of(
        CANVAS_HATE, CANVAS_NSFW, CANVAS_MULTI, CANVAS_BOTS, CANVAS_ABUSE, CANVAS_QR,
        CHAT_CIVILITY, CHAT_SPAM, CHAT_LINKS, CHAT_PERSONAL);

    private BanRules() {}

    /** "<label>. <details>", or the label alone when there are no details. */
    public static String reason(Rule rule, String details) {
        String d = details == null ? "" : details.trim();
        if (d.isEmpty()) return rule.label();
        return rule.label() + ". " + Character.toUpperCase(d.charAt(0)) + d.substring(1);
    }

    public static Optional<Rule> byId(String id) {
        if (id == null) return Optional.empty();
        String wanted = id.trim();
        return ALL.stream().filter(rule -> rule.id().equals(wanted)).findFirst();
    }

    public static Optional<Rule> ruleOf(String reason) {
        if (reason == null) return Optional.empty();
        String r = reason.trim();
        return ALL.stream().filter(rule -> r.equals(rule.label()) || r.startsWith(rule.label() + ".")).findFirst();
    }

    /**
     * Why a staff-written reason is refused, or empty when it is fine: it must start with exactly
     * one rule label, name no second rule, and carry details where the rule needs them.
     */
    public static Optional<String> check(String reason) {
        Optional<Rule> rule = ruleOf(reason);
        if (rule.isEmpty()) {
            return Optional.of("Powód bana musi zaczynać się od jednej zasady z listy, np. \"" + CANVAS_MULTI.label() + ". Szczegóły\".");
        }
        String details = reason.trim().substring(rule.get().label().length()).replaceFirst("^\\.\\s*", "");
        String lower = details.toLowerCase();
        if (lower.contains("zasada nr") || lower.contains("zasady nr")) {
            return Optional.of("Powód bana podaje jedną zasadę. Przy kilku naruszeniach wybierz najważniejsze, a resztę opisz w zgłoszeniu.");
        }
        if (rule.get().detailsRequired() && details.isBlank()) {
            String hint = rule.get().detailsHint();
            return Optional.of("Przy tej zasadzie podaj szczegóły (" + Character.toLowerCase(hint.charAt(0)) + hint.substring(1) + ").");
        }
        return Optional.empty();
    }

    /** The list for the ban dialogs (CanvasInfo.banRules). */
    public static List<Rule> list() {
        return new ArrayList<>(ALL);
    }
}
