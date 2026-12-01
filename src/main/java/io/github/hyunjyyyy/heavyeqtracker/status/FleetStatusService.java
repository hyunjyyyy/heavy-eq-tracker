package io.github.hyunjyyyy.heavyeqtracker.status;

import io.github.hyunjyyyy.heavyeqtracker.location.latest.LatestLocation;
import io.github.hyunjyyyy.heavyeqtracker.location.latest.LatestLocationCache;
import io.github.hyunjyyyy.heavyeqtracker.zone.EquipmentZonePresence;
import io.github.hyunjyyyy.heavyeqtracker.zone.EquipmentZonePresenceRepository;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

@Service
public class FleetStatusService {

    private final StringRedisTemplate redis;
    private final ObjectMapper objectMapper;
    private final EquipmentZonePresenceRepository presenceRepository;

    public FleetStatusService(StringRedisTemplate redis, ObjectMapper objectMapper,
                              EquipmentZonePresenceRepository presenceRepository) {
        this.redis = redis;
        this.objectMapper = objectMapper;
        this.presenceRepository = presenceRepository;
    }

    public List<EquipmentStatus> fleet(long siteId) {
        Set<String> ids = redis.opsForZSet().range(LatestLocationCache.fleetKey(siteId), 0, -1);
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        // 2. loc:{id}를 MGET 한 번에
        List<String> keys = ids.stream().map(id -> "loc:" + id).toList();
        List<String> jsons = redis.opsForValue().multiGet(keys);

        // 3. 현재 구역은 DB presence 전체 1회 (행이 적다)
        Map<Long, List<Long>> zonesByEquipment = presenceRepository.findAll().stream()
                .collect(Collectors.groupingBy(EquipmentZonePresence::getEquipmentId,
                        Collectors.mapping(EquipmentZonePresence::getZoneId, Collectors.toList())));

        List<EquipmentStatus> out = new ArrayList<>();
        int i = 0;
        for (String id : ids) {
            String json = jsons == null ? null : jsons.get(i++);
            LatestLocation latest = json == null ? null : objectMapper.readValue(json, LatestLocation.class);
            /* loc:은 장비 단위 키라 다른 현장으로 옮겨 간 장비의 위치일 수 있다. fleet에 남은 멤버를 믿지 않는다 */
            if (latest != null && !Long.valueOf(siteId).equals(latest.siteId())) {
                continue;
            }
            Long equipmentId = Long.valueOf(id);
            out.add(new EquipmentStatus(equipmentId, latest, zonesByEquipment.getOrDefault(equipmentId, List.of())));
        }
        return out;
    }
}
