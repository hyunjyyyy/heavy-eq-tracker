package io.github.hyunjyyyy.heavyeqtracker.location.ingest;

import io.github.hyunjyyyy.heavyeqtracker.location.pipeline.LocationEventProducer;
import io.github.hyunjyyyy.heavyeqtracker.location.pipeline.LocationMessage;

import io.github.hyunjyyyy.heavyeqtracker.equipment.EquipmentNotFoundException;
import io.github.hyunjyyyy.heavyeqtracker.equipment.EquipmentRepository;
import io.github.hyunjyyyy.heavyeqtracker.site.EquipmentSiteAssignment;
import io.github.hyunjyyyy.heavyeqtracker.site.EquipmentSiteAssignmentRepository;
import org.springframework.stereotype.Service;

import java.time.Instant;

@Service
public class LocationIngestService {

    private final IdempotencyStore store;
    private final EquipmentRepository equipmentRepository;
    private final EquipmentSiteAssignmentRepository assignments;
    private final LocationEventProducer producer;
    private final IngestProperties props;

    public LocationIngestService(IdempotencyStore store,
                                 EquipmentRepository equipmentRepository,
                                 EquipmentSiteAssignmentRepository assignments,
                                 LocationEventProducer producer,
                                 IngestProperties props) {
        this.store = store;
        this.equipmentRepository = equipmentRepository;
        this.assignments = assignments;
        this.producer = producer;
        this.props = props;
    }

    public LocationAccepted ingest(LocationReport report, String idempotencyKey) {
        /* 미래 시각이 저장되면 그 장비의 정상 보고가 전부 "늦은 위치"가 돼 그 시각이 지날 때까지 판정·캐시가 멈춘다.
           멱등키를 잡기 전에 거절해, 단말이 시계를 고친 뒤 같은 키로 다시 보낼 수 있게 한다 */
        if (report.recordedAt().isAfter(Instant.now().plus(props.maxFutureSkew()))) {
            throw new RecordedAtInFutureException(report.recordedAt(), props.maxFutureSkew());
        }
        if (!store.tryAcquire(idempotencyKey)) {
            return new LocationAccepted(idempotencyKey);
        }
        try {
            /* 받은 시각이 아니라 찍힌 시각의 현장. 끊겼다가 늦게 온 위치도 찍힌 곳의 현장으로 간다(#30 결정 1) */
            long siteId = assignments.findAt(report.equipmentId(), report.recordedAt())
                    .map(EquipmentSiteAssignment::getSiteId)
                    .orElseThrow(() -> equipmentRepository.existsById(report.equipmentId())
                            ? new NoSiteAssignmentException(report.equipmentId(), report.recordedAt())
                            : new EquipmentNotFoundException(report.equipmentId()));
            producer.publish(toMessage(report, idempotencyKey, siteId));
        } catch (RuntimeException e) {
            store.release(idempotencyKey);
            throw e;
        }
        return new LocationAccepted(idempotencyKey);
    }

    /* 메시지(pipeline)가 요청 형식(ingest)을 모르게 변환은 여기서 한다 */
    private static LocationMessage toMessage(LocationReport r, String idempotencyKey, long siteId) {
        return new LocationMessage(idempotencyKey, r.equipmentId(), siteId, r.lat(), r.lon(),
                r.speedKmh(), r.heading(), r.fixType(), r.horizontalAccuracyM(),
                r.recordedAt(), Instant.now());
    }
}
