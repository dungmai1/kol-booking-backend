package kolbooking.datn.ai.service;

import kolbooking.datn.ai.dto.AiPlanning.CategoryOption;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class AiRefinementHintsTest {
    private final List<CategoryOption> catalog = List.of(new CategoryOption("beauty", "Beauty"),
            new CategoryOption("fashion", "Fashion"), new CategoryOption("travel", "Travel"));

    @Test
    void readsExplicitKolReferences() {
        assertThat(read("so sánh KOL 44 và 73").kolIds()).containsExactly(44L, 73L);
        assertThat(read("so sánh hai KOL này").kolIds()).isEmpty();
        assertThat(read("so sánh KOL 44 và 73 và 91 và 12 và 5").kolIds()).isEmpty();
    }

    @Test
    void readsFollowerBounds() {
        var hints = read("dưới 300k follower");
        assertThat(hints.maxFollowers()).isEqualTo(300000L);
        assertThat(hints.minFollowers()).isNull();
        hints = read("từ 100k đến 300k follower");
        assertThat(hints.minFollowers()).isEqualTo(100000L);
        assertThat(hints.maxFollowers()).isEqualTo(300000L);
    }

    @Test
    void anAmountOnlyCountsForTheQuestionItAnswers() {
        // "300k đến 500k" after a follower question is followers, after a budget question is a
        // budget, and on its own it is nothing this layer may guess.
        assertThat(read("300k đến 500k").hasFollowers()).isFalse();
        assertThat(read("300k đến 500k").hasBudget()).isFalse();
        var followers = read("300k đến 500k", List.of("FOLLOWERS"));
        assertThat(followers.minFollowers()).isEqualTo(300000L);
        assertThat(followers.maxFollowers()).isEqualTo(500000L);
        var budget = read("300k đến 500k", List.of("BUDGET"));
        assertThat(budget.minBudgetVnd()).isEqualTo("300000");
        assertThat(budget.maxBudgetVnd()).isEqualTo("500000");
        assertThat(budget.hasFollowers()).isFalse();
    }

    @Test
    void readsBudgetBoundsAndScope() {
        var hints = read("thời trang TikTok 5-10 triệu");
        assertThat(hints.minBudgetVnd()).isEqualTo("5000000");
        assertThat(hints.maxBudgetVnd()).isEqualTo("10000000");
        assertThat(hints.budgetScope()).isEqualTo(AiRefinementHints.BudgetScope.PER_PACKAGE);
        assertThat(hints.categorySlug()).isEqualTo("fashion");
        assertThat(read("mỗi gói 300k").maxBudgetVnd()).isEqualTo("300000");
        assertThat(read("tổng ngân sách chiến dịch 20 triệu").budgetScope())
                .isEqualTo(AiRefinementHints.BudgetScope.TOTAL);
        assertThat(read("chiến dịch này, mỗi gói 8 triệu").budgetScope())
                .isEqualTo(AiRefinementHints.BudgetScope.PER_PACKAGE);
        assertThat(read("cả chiến dịch 40 triệu").budgetScope())
                .isEqualTo(AiRefinementHints.BudgetScope.TOTAL);
    }

    @Test
    void negationAndRemovalLeaveNothingBehind() {
        assertThat(read("không cần ở Hà Nội").city()).isNull();
        assertThat(read("không cần làm đẹp nữa").categorySlug()).isNull();
        assertThat(read("không phải làm đẹp").categorySlug()).isNull();
        assertThat(read("bỏ giới hạn dưới 300k follower").hasFollowers()).isFalse();
        // "not under"/"not over" is the opposite bound: no guess, the planner reads it.
        assertThat(read("không dưới 300k follower").hasFollowers()).isFalse();
        assertThat(read("không trên 100k follower").hasFollowers()).isFalse();
        assertThat(read("không quá 300k follower").maxFollowers()).isEqualTo(300000L);
    }

    @Test
    void aPassingMentionIsNotAConstraint() {
        var hints = read("Tôi đang ở Hà Nội, tìm KOL làm đẹp");
        assertThat(hints.city()).isNull();
        assertThat(hints.categorySlug()).isEqualTo("beauty");
        assertThat(read("Tôi bán mỹ phẩm, cần KOL du lịch").categorySlug()).isNull();
    }

    @Test
    void ranksCountsAndDatesAreNotAmounts() {
        // Each of these states one number only, so a rank, a count or a year cannot hide behind a
        // later amount.
        assertThat(read("top 5 ngân sách").hasBudget()).isFalse();
        assertThat(read("top 10 KOL").hasFollowers()).isFalse();
        assertThat(read("ngân sách năm 2026").hasBudget()).isFalse();
        var hints = read("top 5 ngân sách 20 triệu");
        assertThat(hints.maxBudgetVnd()).isEqualTo("20000000");
        assertThat(hints.minBudgetVnd()).isNull();
        assertThat(read("ngân sách năm 2026 là 20 triệu").maxBudgetVnd()).isEqualTo("20000000");
    }

    @Test
    void readsCityAndLeavesAmbiguousPhrasesEmpty() {
        assertThat(read("khu vực Hà Nội").city()).isEqualTo("Hà Nội");
        assertThat(read("Hà Nội hoặc Hồ Chí Minh").city()).isNull();
        assertThat(read("thời trang và làm đẹp").categorySlug()).isNull();
    }

    private AiRefinementHints.Hints read(String message) {
        return read(message, List.of());
    }

    private AiRefinementHints.Hints read(String message, List<String> pending) {
        return AiRefinementHints.read(message, catalog, pending);
    }
}
