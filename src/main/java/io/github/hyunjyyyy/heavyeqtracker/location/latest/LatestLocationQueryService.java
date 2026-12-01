package io.github.hyunjyyyy.heavyeqtracker.location.latest;

import io.github.hyunjyyyy.heavyeqtracker.location.store.LocationEventRepository;
import io.github.hyunjyyyy.heavyeqtracker.site.EquipmentSiteAssignmentRepository;

import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.Optional;

@Service
public class LatestLocationQueryService {

    private final LatestLocationCache cache;
    private final LocationEventRepository eventRepository;
    private final EquipmentSiteAssignmentRepository assignments;
    private final LatestLocationFiller filler;

    public LatestLocationQueryService(LatestLocationCache cache, LocationEventRepository eventRepository,
                                      EquipmentSiteAssignmentRepository assignments, LatestLocationFiller filler) {
        this.cache = cache;
        this.eventRepository = eventRepository;
        this.assignments = assignments;
        this.filler = filler;
    }

    /* 트랜잭션을 열지 않는다. 채우기는 잠금이 첫 문장인 자기 트랜잭션에서 해야 한다(LatestLocationFiller) */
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
        /* 옮겨 간 장비의 옛 현장 위치는 돌려주기만 한다. 캐시에 넣으면 이동 때 뺀 fleet:{옛 현장}에 되살아난다.
           여기 확인은 잠금 없이 미리 거르는 것(옮겨 간 장비 조회마다 잠그지 않게)이고, 넣을지는 잠금 안에서 다시 본다 */
        boolean looksCurrent = fromDb.flatMap(l -> assignments.findByEquipmentIdAndAssignedToIsNull(equipmentId)
                .filter(a -> a.covers(l.siteId(), l.recordedAt()))).isPresent();
        if (looksCurrent) {
            filler.fillIfCurrent(equipmentId, Instant.MIN);
        }
        return fromDb;
    }
}
