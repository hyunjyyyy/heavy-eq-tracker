package io.github.hyunjyyyy.heavyeqtracker.location.latest;

import io.github.hyunjyyyy.heavyeqtracker.location.store.LocationEventRepository;
import io.github.hyunjyyyy.heavyeqtracker.site.EquipmentSiteAssignmentRepository;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;

@Service
public class LatestLocationQueryService {

    private final LatestLocationCache cache;
    private final LocationEventRepository eventRepository;
    private final EquipmentSiteAssignmentRepository assignments;

    public LatestLocationQueryService(LatestLocationCache cache, LocationEventRepository eventRepository,
                                      EquipmentSiteAssignmentRepository assignments) {
        this.cache = cache;
        this.eventRepository = eventRepository;
        this.assignments = assignments;
    }

    @Transactional(readOnly = true)
    public Optional<LatestLocation> latestOf(long siteId, Long equipmentId) {
        /* loc:은 장비 단위 키라 다른 현장으로 옮겨 간 장비의 위치일 수 있다. @TenantId는 DB만 막는다 */
        Optional<LatestLocation> cached = cache.get(equipmentId)
                .filter(l -> Long.valueOf(siteId).equals(l.siteId()));
        if (cached.isPresent()) {
            return cached;
        }
        Optional<LatestLocation> fromDb = eventRepository
                .findFirstByEquipmentIdOrderByRecordedAtDesc(equipmentId)
                .map(LatestLocation::from);
        /* 옮겨 간 장비의 옛 현장 위치는 돌려주기만 한다. 캐시에 넣으면 이동 때 뺀 fleet:{옛 현장}에 되살아난다 */
        fromDb.filter(l -> assignments.findByEquipmentIdAndAssignedToIsNull(equipmentId)
                        .filter(a -> a.covers(l.siteId(), l.recordedAt()))
                        .isPresent())
                .ifPresent(cache::put);   // put이 recordedAt을 비교해 새 값을 덮지 않는다
        return fromDb;
    }
}
