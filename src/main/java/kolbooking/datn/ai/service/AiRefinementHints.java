package kolbooking.datn.ai.service;

import kolbooking.datn.ai.dto.AiPlanning.CategoryOption;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Deterministic reading of the one message the user just sent, used only to keep a turn that the
 * model answered with a question (or with a suppressed bound) from losing the facts that message
 * states. A hint never overrides a value the plan set in the same turn.
 *
 * <p>An amount, category word or city is only read when the message puts it in the subject
 * position: a follower/budget cue beside the amount (or that question being the one pending), a
 * topic cue or clause start beside a category word, a location cue beside a city. A negated or
 * removed phrase yields nothing, "top 5" / "10 KOL" / "năm 2026" are counts and dates, not
 * criteria, and an ambiguous message yields no hint at all: the planner keeps owning the
 * interpretation.</p>
 *
 * <p>Folded to lower case without diacritics so "thời trang" and "thoi trang" read the same.</p>
 */
public final class AiRefinementHints {
    public enum BudgetScope { PER_PACKAGE, TOTAL }

    public record Hints(String categorySlug, Long minFollowers, Long maxFollowers, String minBudgetVnd,
                        String maxBudgetVnd, BudgetScope budgetScope, String city, List<Long> kolIds) {
        public static final Hints NONE = new Hints(null, null, null, null, null, null, null, List.of());

        public boolean hasFollowers() { return minFollowers != null || maxFollowers != null; }
        public boolean hasBudget() { return minBudgetVnd != null || maxBudgetVnd != null; }
    }

    private AiRefinementHints() {}

    private enum Subject { FOLLOWERS, BUDGET }

    private record Word(String text, int start, int end) {}
    private record Amount(long value, int first, int last, boolean moneyUnit, long multiplier) {}
    private record AmountRange(Amount first, Amount second) {
        int from() { return first.first(); }
        int to() { return second == null ? first.last() : second.last(); }
    }

    private static final Pattern WORD = Pattern.compile("\\d+(?:[.,]\\d+)*|[a-z]+");
    private static final Pattern KOL_REFERENCE = Pattern.compile("(?<![\\p{L}0-9])(?:kol|koc)\\s*#?\\s*(\\d{1,9})(?![0-9])");
    private static final Pattern HASH_REFERENCE = Pattern.compile("(?<![\\p{L}0-9])#(\\d{1,9})(?![0-9])");
    private static final Pattern JOINED_REFERENCE = Pattern.compile("\\s*(?:,|va|voi|&|\\+|/)\\s*#?(\\d{1,9})(?![0-9])");

    /** A word glued to the amount ("300k", "20 triệu") says what the amount counts. */
    private static final Map<String, Long> UNITS = Map.ofEntries(
            Map.entry("k", 1_000L), Map.entry("nghin", 1_000L), Map.entry("ngan", 1_000L),
            Map.entry("trieu", 1_000_000L), Map.entry("tr", 1_000_000L), Map.entry("ty", 1_000_000_000L));
    private static final Set<String> MONEY_UNITS = Set.of("trieu", "tr", "ty");

    private static final List<String> FOLLOWER_PHRASES = List.of("follower", "followers", "fl", "sub",
            "subscriber", "theo doi");
    private static final List<String> BUDGET_PHRASES = List.of("ngan sach", "budget", "gia", "goi", "phi",
            "vnd", "dong", "chi phi", "package");
    private static final List<String> MAX_PHRASES = List.of("duoi", "it hon", "nho hon", "toi da", "khong qua",
            "max", "tro xuong");
    private static final List<String> MIN_PHRASES = List.of("tren", "hon", "lon hon", "toi thieu", "it nhat", "min",
            "tro len", "tu");
    private static final List<String> TREND_PHRASES = List.of("tang", "mo rong", "nang");
    /** "không dưới"/"không trên" invert the bound they precede: leave those to the planner. */
    private static final List<String> NEGATION_PHRASES = List.of("khong can", "khong phai", "khong con",
            "khong mun", "khong muon", "khong o", "khong tai", "khong dung", "khong lay", "khong duoi", "khong tren",
            "khong it hon", "khong nho hon", "khong toi da", "khong toi thieu", "loai bo", "loai",
            "bo", "xoa", "huy", "tranh", "without", "not", "remove", "clear", "no");
    private static final Set<String> COUNT_BEFORE = Set.of("top", "hang", "muc", "so", "thu", "lan", "dot");
    private static final Set<String> COUNT_AFTER = Set.of("kol", "koc", "nguoi", "profile", "bai", "video",
            "suat", "ket", "qua", "muc", "hang", "khach", "nhan", "hieu", "viet", "shop");
    private static final Set<String> YEAR_BEFORE = Set.of("nam", "ngay", "thang", "quy", "tuan");
    private static final List<String> TOTAL_PHRASES = List.of("tong", "chien dich", "campaign", "ca chien dich",
            "toan bo ngan sach", "tong ngan sach");
    private static final List<String> PER_PACKAGE_PHRASES = List.of("moi goi", "goi", "moi bai", "moi video",
            "moi kol", "moi koc", "moi hop dong", "moi post", "per package", "per post", "moi lan", "moi nguoi");
    private static final List<String> TOPIC_CUES = List.of("kol", "koc", "tim", "tim kiem", "ve", "danh muc",
            "nganh", "linh vuc", "san pham", "chu de", "the loai", "review", "quang cao", "category", "topic", "cho");
    private static final List<String> LOCATION_CUES = List.of("o", "tai", "khu vuc", "thanh pho", "tp", "tinh",
            "location", "area", "dia ban", "mien");
    private static final List<String> FIRST_PERSON = List.of("toi", "minh", "chung toi", "cong ty", "brand",
            "shop", "cua toi", "ben minh");

    /** Words mapped to the catalog slug they mean; a slug missing from the live catalog is never applied. */
    private static final Map<String, String> CATEGORY_SYNONYMS = new LinkedHashMap<>();
    private static final List<String> CITIES = List.of("Hà Nội", "Hồ Chí Minh", "Đà Nẵng", "Hải Phòng", "Cần Thơ",
            "Huế", "Nha Trang", "Đà Lạt", "Vũng Tàu", "Quy Nhơn", "Biên Hòa", "Buôn Ma Thuột", "Bắc Ninh", "Lai Châu");
    private static final Map<String, String> CITY_ALIASES = Map.ofEntries(
            Map.entry("hcm", "Hồ Chí Minh"), Map.entry("tp hcm", "Hồ Chí Minh"), Map.entry("tphcm", "Hồ Chí Minh"),
            Map.entry("sai gon", "Hồ Chí Minh"));

    static {
        synonym("beauty", "lam dep", "my pham", "trang diem", "makeup", "skincare", "cham soc da", "cosmetic",
                "beauty", "nuoc hoa");
        synonym("fashion", "thoi trang", "quan ao", "giay dep", "fashion", "tui xach", "phu kien thoi trang");
        synonym("food", "am thuc", "do an", "nha hang", "an uong", "food", "do uong", "banh");
        synonym("tech", "cong nghe", "tech", "dien thoai", "dien tu", "laptop", "may tinh");
        synonym("lifestyle", "doi song", "lifestyle", "noi that", "gia dung");
        synonym("travel", "du lich", "travel", "kham pha", "resort", "khach san");
        synonym("fitness", "the thao", "fitness", "gym", "yoga", "suc khoe", "chay bo");
        synonym("entertainment", "giai tri", "entertainment", "phim", "am nhac");
        synonym("gaming", "game", "gaming", "esports", "tro choi");
        synonym("education", "giao duc", "education", "hoc tap", "hoc online");
        synonym("parenting", "parenting", "me bau", "nuoi con", "tre em", "em be");
        synonym("finance", "tai chinh", "finance", "dau tu", "ngan hang", "bao hiem");
    }

    private static void synonym(String slug, String... words) {
        for (String word : words) CATEGORY_SYNONYMS.put(word, slug);
    }

    public static Hints read(String message, List<CategoryOption> catalog, List<String> pendingSlots) {
        if (message == null || message.isBlank()) return Hints.NONE;
        String text = fold(message);
        List<Word> words = words(text);
        Set<String> slugs = new LinkedHashSet<>();
        for (CategoryOption option : catalog) slugs.add(option.slug());
        List<String> pending = pendingSlots == null ? List.of() : pendingSlots;

        String category = category(words, text, slugs, pending);
        String city = city(words, text, pending);
        Bounds bounds = new Bounds();
        amounts(words, text, pending, bounds);
        return new Hints(category, bounds.followers.min, bounds.followers.max,
                bounds.budget.min == null ? null : Long.toString(bounds.budget.min),
                bounds.budget.max == null ? null : Long.toString(bounds.budget.max),
                bounds.scope(words), city, references(text));
    }

    private static final class Bounds {
        private final Span followers = new Span();
        private final Span budget = new Span();

        /** An explicit per-package phrase wins over campaign wording; a bare amount is a package bound. */
        private BudgetScope scope(List<Word> words) {
            if (budget.min == null && budget.max == null) return null;
            if (containsPhrase(words, 0, words.size() - 1, PER_PACKAGE_PHRASES)) return BudgetScope.PER_PACKAGE;
            if (containsPhrase(words, 0, words.size() - 1, TOTAL_PHRASES)) return BudgetScope.TOTAL;
            return BudgetScope.PER_PACKAGE;
        }
    }

    private static final class Span {
        private Long min;
        private Long max;
    }

    // ---------------------------------------------------------------- amounts

    private static void amounts(List<Word> words, String text, List<String> pending, Bounds bounds) {
        int index = 0;
        while (index < words.size()) {
            AmountRange range = range(words, text, index);
            if (range == null) {
                index++;
                continue;
            }
            Subject subject = range.first() != null && usable(words, range) ? subject(words, range, pending) : null;
            if (subject != null) {
                Span span = subject == Subject.FOLLOWERS ? bounds.followers : bounds.budget;
                if (range.second() != null) {
                    long low = Math.min(range.first().value(), range.second().value());
                    long high = Math.max(range.first().value(), range.second().value());
                    span.min = low;
                    span.max = high;
                } else {
                    decide(words, range.first(), subject, span);
                }
            }
            index = range.to() + 1;
        }
    }

    /** A number with no bound word: a budget reads it as a ceiling, followers need one. */
    private static void decide(List<Word> words, Amount amount, Subject subject, Span span) {
        int from = Math.max(0, amount.first() - 3), to = Math.min(words.size() - 1, amount.last() + 3);
        boolean max = containsPhrase(words, from, to, MAX_PHRASES) || containsPhrase(words, from, to, TREND_PHRASES);
        boolean min = containsPhrase(words, from, to, MIN_PHRASES);
        if (min && !max) span.min = amount.value();
        else if (max) span.max = amount.value();
        else if (subject == Subject.BUDGET) span.max = amount.value();
    }

    private static AmountRange range(List<Word> words, String text, int index) {
        Amount first = amount(words, index);
        if (first == null) return null;
        int after = first.last() + 1;
        Amount second = null;
        if (after < words.size()) {
            String word = words.get(after).text();
            if (word.equals("den") || word.equals("toi")) {
                second = amount(words, after + 1);
            } else {
                String gap = text.substring(words.get(first.last()).end(), words.get(after).start()).strip();
                if (gap.equals("-") || gap.equals("–") || gap.equals("~")) second = amount(words, after);
            }
        }
        if (second != null && first.last() == first.first() && second.last() > second.first()) {
            // "5-10 triệu": a unit written once at the end applies to both ends of the range.
            first = new Amount(Math.round(first.value() * second.multiplier()), first.first(), first.last(),
                    second.moneyUnit(), second.multiplier());
        }
        return new AmountRange(first, second);
    }

    private static Amount amount(List<Word> words, int index) {
        if (index < 0 || index >= words.size()) return null;
        String word = words.get(index).text();
        if (!word.matches("\\d+(?:[.,]\\d+)*")) return null;
        Double value = number(word);
        if (value == null) return null;
        long multiplier = 1;
        int last = index;
        Long unit = unit(words, index + 1);
        if (unit != null) {
            multiplier = unit;
            last = index + 1;
        }
        double scaled = value * multiplier;
        if (scaled < 0 || scaled > 1e15) return null;
        return new Amount(Math.round(scaled), index, last,
                MONEY_UNITS.contains(words.get(last).text()) && last != index, multiplier);
    }

    /** "ngàn" is a thousand, but "ngân sách" is not one: the next word decides. */
    private static Long unit(List<Word> words, int index) {
        if (index >= words.size()) return null;
        String word = words.get(index).text();
        if (word.equals("ngan") && index + 1 < words.size() && words.get(index + 1).text().equals("sach")) return null;
        return UNITS.get(word);
    }

    /** "8.000.000" and "8,000,000" are thousands separators; "1,5" is a decimal comma. */
    private static Double number(String raw) {
        String cleaned = raw.matches("\\d{1,3}([.,]\\d{3})+")
                ? raw.replace(".", "").replace(",", "") : raw.replace(',', '.');
        try {
            return Double.parseDouble(cleaned);
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static boolean usable(List<Word> words, AmountRange range) {
        if (negated(words, range.first().first())) return false;
        if (range.second() != null && negated(words, range.second().first())) return false;
        if (counted(words, range.first())) return false;
        if (range.second() != null && counted(words, range.second())) return false;
        return !year(words, range.first()) && (range.second() == null || !year(words, range.second()));
    }

    private static Subject subject(List<Word> words, AmountRange range, List<String> pending) {
        int from = Math.max(0, range.from() - 3), to = Math.min(words.size() - 1, range.to() + 3);
        boolean followers = containsPhrase(words, from, to, FOLLOWER_PHRASES);
        boolean money = containsPhrase(words, from, to, BUDGET_PHRASES)
                || range.first().moneyUnit() || (range.second() != null && range.second().moneyUnit());
        if (followers && money) return null;
        if (followers) return Subject.FOLLOWERS;
        if (money) return Subject.BUDGET;
        if (pending.contains("FOLLOWERS")) return Subject.FOLLOWERS;
        if (pending.contains("BUDGET") || pending.contains("BUDGET_SCOPE")) return Subject.BUDGET;
        return null;
    }

    /** "top 5", "10 KOL", "hạng 3": a rank or a count of what to return, never a criterion. */
    private static boolean counted(List<Word> words, Amount amount) {
        int before = amount.first() - 1;
        if (before >= 0 && COUNT_BEFORE.contains(words.get(before).text())) return true;
        int after = amount.last() + 1;
        return after < words.size() && COUNT_AFTER.contains(words.get(after).text());
    }

    /** "năm 2026", "tháng 5": a date, not a bound. */
    private static boolean year(List<Word> words, Amount amount) {
        int before = amount.first() - 1;
        if (before >= 0 && YEAR_BEFORE.contains(words.get(before).text())) return true;
        return !amount.moneyUnit() && amount.value() >= 1900 && amount.value() <= 2100
                && words.get(amount.last()).text().equals(Long.toString(amount.value()));
    }

    // ------------------------------------------------------- category & city

    private static String category(List<Word> words, String text, Set<String> slugs, List<String> pending) {
        Set<String> present = new LinkedHashSet<>();
        Set<String> subject = new LinkedHashSet<>();
        for (Map.Entry<String, String> entry : CATEGORY_SYNONYMS.entrySet()) {
            if (!slugs.contains(entry.getValue())) continue;
            Mention mention = mention(words, text, entry.getKey(), TOPIC_CUES, pending.contains("CATEGORY"));
            if (mention.present()) present.add(entry.getValue());
            if (mention.subject()) subject.add(entry.getValue());
        }
        // Two categories in one sentence is not a choice this layer may make; the planner decides.
        return present.size() == 1 && subject.size() == 1 ? subject.iterator().next() : null;
    }

    private static String city(List<Word> words, String text, List<String> pending) {
        Set<String> present = new LinkedHashSet<>();
        Set<String> subject = new LinkedHashSet<>();
        for (String name : CITIES) {
            Mention mention = mention(words, text, fold(name), LOCATION_CUES, pending.contains("LOCATION"));
            if (mention.present()) present.add(name);
            if (mention.subject()) subject.add(name);
        }
        for (Map.Entry<String, String> alias : CITY_ALIASES.entrySet()) {
            Mention mention = mention(words, text, fold(alias.getKey()), LOCATION_CUES, pending.contains("LOCATION"));
            if (mention.present()) present.add(alias.getValue());
            if (mention.subject()) subject.add(alias.getValue());
        }
        return present.size() == 1 && subject.size() == 1 ? subject.iterator().next() : null;
    }

    /** present: the phrase is in the message and not negated; subject: the message is about it. */
    private record Mention(boolean present, boolean subject) {}

    /**
     * True when the phrase occurs as words, is not negated, and the message marks it as the subject:
     * a cue beside it, or it opening its clause (never after a first-person cue: "tôi ở Hà Nội" is
     * where the brand sits, not where the KOL must live).
     */
    private static Mention mention(List<Word> words, String text, String phrase, List<String> cues,
                                   boolean pendingQuestion) {
        List<String> target = List.of(phrase.split(" "));
        boolean present = false;
        boolean subject = false;
        for (int start = 0; start + target.size() <= words.size(); start++) {
            if (!matches(words, start, target)) continue;
            if (negated(words, start)) continue;
            present = true;
            if (pendingQuestion) {
                subject = true;
                continue;
            }
            int end = start + target.size() - 1;
            int from = Math.max(0, start - 3), to = Math.min(words.size() - 1, end + 3);
            if (containsPhrase(words, from, to, FIRST_PERSON)) continue;
            if (containsPhrase(words, from, to, cues) || opensClause(words, text, start)) subject = true;
        }
        return new Mention(present, subject);
    }

    private static boolean opensClause(List<Word> words, String text, int index) {
        if (index == 0) return true;
        String gap = text.substring(words.get(index - 1).end(), words.get(index).start()).strip();
        return gap.contains(",") || gap.contains(".") || gap.contains(";") || gap.contains("!");
    }

    // ------------------------------------------------------------- references

    /** "so sánh KOL 44 và 73" / "#44 #73": only explicit KOL references, never a bare number pair. */
    private static List<Long> references(String text) {
        Set<Long> ids = new LinkedHashSet<>();
        for (Pattern pattern : List.of(KOL_REFERENCE, HASH_REFERENCE)) {
            Matcher matcher = pattern.matcher(text);
            int from = 0;
            while (from < text.length() && matcher.find(from)) {
                long id = Long.parseLong(matcher.group(1));
                if (id > 0) ids.add(id);
                from = joined(text, matcher.end(), ids);
            }
        }
        return ids.size() >= 2 && ids.size() <= 4 ? List.copyOf(ids) : List.of();
    }

    private static int joined(String text, int from, Set<Long> ids) {
        int cursor = from;
        Matcher joined = JOINED_REFERENCE.matcher(text.substring(cursor));
        while (joined.lookingAt()) {
            long id = Long.parseLong(joined.group(1));
            if (id > 0) ids.add(id);
            cursor += joined.end();
            joined = JOINED_REFERENCE.matcher(text.substring(cursor));
        }
        return cursor;
    }

    // ------------------------------------------------------------------ words

    private static List<Word> words(String text) {
        List<Word> out = new ArrayList<>();
        Matcher matcher = WORD.matcher(text);
        while (matcher.find()) out.add(new Word(matcher.group(), matcher.start(), matcher.end()));
        return out;
    }

    private static boolean matches(List<Word> words, int start, List<String> phrase) {
        for (int offset = 0; offset < phrase.size(); offset++) {
            if (!words.get(start + offset).text().equals(phrase.get(offset))) return false;
        }
        return true;
    }

    private static boolean containsPhrase(List<Word> words, int from, int to, List<String> phrases) {
        if (from < 0) from = 0;
        if (to >= words.size()) to = words.size() - 1;
        for (String phrase : phrases) {
            List<String> target = List.of(phrase.split(" "));
            for (int start = from; start + target.size() - 1 <= to; start++) {
                if (matches(words, start, target)) return true;
            }
        }
        return false;
    }

    private static boolean negated(List<Word> words, int index) {
        return containsPhrase(words, Math.max(0, index - 4), index - 1, NEGATION_PHRASES);
    }

    static String fold(String value) {
        String decomposed = Normalizer.normalize(value, Normalizer.Form.NFD).replaceAll("\\p{M}+", "");
        return decomposed.replace('đ', 'd').replace('Đ', 'D').toLowerCase(Locale.ROOT);
    }
}
