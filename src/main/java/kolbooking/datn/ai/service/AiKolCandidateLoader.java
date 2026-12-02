package kolbooking.datn.ai.service;

import kolbooking.datn.ai.service.KolRecommendationRanker.Candidate;
import kolbooking.datn.booking.domain.BookingStatus;
import kolbooking.datn.booking.repository.BookingRepository;
import kolbooking.datn.kol.repository.KolAiReadRepository;
import kolbooking.datn.kol.repository.KolAiReadRepository.ChannelRow;
import kolbooking.datn.kol.repository.KolAiReadRepository.PackageRow;
import kolbooking.datn.kol.repository.KolAiReadRepository.Row;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Batch candidate projection shared by search and comparison: one query per fact kind for the whole
 * id list (profiles with eligibility re-check, channels, packages, categories, completed bookings),
 * never one query per KOL.
 */
@Component
@RequiredArgsConstructor
public class AiKolCandidateLoader {
    private final KolAiReadRepository readRepository;
    private final BookingRepository bookings;

    public record Loaded(Map<Long, Candidate> byId) {
        public int size() {
            return byId.size();
        }
    }

    public Loaded load(List<Long> kolIds) {
        if (kolIds.isEmpty()) return new Loaded(Map.of());
        Map<Long, Row> rows = readRepository.load(kolIds);
        Map<Long, List<ChannelRow>> channels = readRepository.channels(kolIds);
        Map<Long, List<PackageRow>> packages = readRepository.packages(kolIds);
        Map<Long, List<String>> categories = readRepository.categorySlugs(kolIds);
        Map<Long, Long> completed = completedBookings(kolIds);

        Map<Long, Candidate> byId = new LinkedHashMap<>();
        for (Long kolId : kolIds) {
            Row row = rows.get(kolId);
            if (row == null) continue; // eligibility re-check dropped it
            byId.put(kolId, new Candidate(row, channels.getOrDefault(kolId, List.of()),
                    packages.getOrDefault(kolId, List.of()), categories.getOrDefault(kolId, List.of()),
                    completed.getOrDefault(kolId, 0L)));
        }
        return new Loaded(byId);
    }

    private Map<Long, Long> completedBookings(List<Long> kolIds) {
        return bookings.countByKolProfileIdsAndStatuses(kolIds, EnumSet.of(BookingStatus.COMPLETED)).stream()
                .collect(Collectors.toMap(row -> ((Number) row[0]).longValue(), row -> ((Number) row[1]).longValue(),
                        Long::sum));
    }
}
