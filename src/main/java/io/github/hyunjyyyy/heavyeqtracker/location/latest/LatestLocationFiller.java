package io.github.hyunjyyyy.heavyeqtracker.location.latest;

import io.github.hyunjyyyy.heavyeqtracker.equipment.EquipmentRepository;
import io.github.hyunjyyyy.heavyeqtracker.location.LocationEvent;
import io.github.hyunjyyyy.heavyeqtracker.location.store.LocationEventRepository;
import io.github.hyunjyyyy.heavyeqtracker.site.EquipmentSiteAssignment;
import io.github.hyunjyyyy.heavyeqtracker.site.EquipmentSiteAssignmentRepository;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Optional;

/* DB에서 읽어 Redis를 고치는 두 작업(채우기, fleet에서 빼기)을 이동 API와 같은 장비 잠금 안에서 한다.
   이동은 잠금을 쥔 채 배정을 바꾸고 커밋한 뒤에 fleet:{옛 현장}에서 뺀다. 그래서 잠금 안에서 본 배정으로
   Redis를 고치면, 이동이 그 뒤에 와도 이동의 정리가 우리 쓰기보다 나중이라 옛 현장에 남지 않는다.
   잠금이 트랜잭션의 첫 문장이어야 한다. 먼저 다른 조회를 하면 그때 스냅샷이 잡혀(REPEATABLE READ)
   잠금을 얻은 뒤에도 이동 전 배정이 보인다. */
@Component
public class LatestLocationFiller {

    private final EquipmentRepository equipmentRepository;
    private final EquipmentSiteAssignmentRepository assignments;
    private final LocationEventRepository events;
    private final LatestLocationCache cache;
    private final StringRedisTemplate redis;

    public LatestLocationFiller(EquipmentRepository equipmentRepository, EquipmentSiteAssignmentRepository assignments,
                                LocationEventRepository events, LatestLocationCache cache, StringRedisTemplate redis) {
        this.equipmentRepository = equipmentRepository;
        this.assignments = assignments;
        this.events = events;
        this.cache = cache;
        this.redis = redis;
    }

    /** 지금 보이는 현장(SiteContext)의 마지막 위치가 열린 배정의 것이고 notBefore 이후면 캐시에 넣는다. 넣을 만했으면 true */
    @Transactional
    public boolean fillIfCurrent(Long equipmentId, Instant notBefore) {
        if (equipmentRepository.findWithLockById(equipmentId).isEmpty()) {
            return false;
        }
        Optional<EquipmentSiteAssignment> open = assignments.findByEquipmentIdAndAssignedToIsNull(equipmentId);
        Optional<LocationEvent> current = events.findFirstByEquipmentIdOrderByRecordedAtDesc(equipmentId)
                .filter(e -> !e.getRecordedAt().isBefore(notBefore))
                .filter(e -> open.filter(a -> a.covers(e.getSiteId(), e.getRecordedAt())).isPresent());
        current.ifPresent(e -> cache.put(LatestLocation.from(e)));   // put이 recordedAt을 비교해 새 값을 덮지 않는다
        return current.isPresent();
    }

    /** 장비가 지금 그 현장 소속이 아니면 fleet:{현장}에서 뺀다. 뺐으면 true */
    @Transactional
    public boolean removeFromFleetUnlessAssigned(long siteId, Long equipmentId) {
        boolean assigned = equipmentRepository.findWithLockById(equipmentId).isPresent()
                && assignments.findByEquipmentIdAndAssignedToIsNull(equipmentId)
                        .filter(a -> a.getSiteId() == siteId)
                        .isPresent();
        if (!assigned) {
            redis.opsForZSet().remove(LatestLocationCache.fleetKey(siteId), String.valueOf(equipmentId));
        }
        return !assigned;
    }
}
