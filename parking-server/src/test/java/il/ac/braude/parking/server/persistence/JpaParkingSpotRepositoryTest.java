package il.ac.braude.parking.server.persistence;

import il.ac.braude.parking.common.ParkingSpotDTO;
import il.ac.braude.parking.server.ParkingSpotRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Isolated Persistence Layer Test Suite (Hibernate / JPA over MySQL).
 *
 * Progression guide:
 * - test01 passes IMMEDIATELY out of the box (verifies persistence.xml + Hibernate hbm2ddl.auto=validate).
 * - test02 turns GREEN after completing TODO 1 & TODO 2 (ParkingSpotEntity + JPQL findByZone / findById).
 * - test03 turns GREEN after completing TODO 3 (JPA EntityTransaction + @Version Optimistic Locking).
 * - test04 turns GREEN after completing TODO 4 (releaseSpot + bulk JPQL resetAllSpotsForTesting).
 * - test05 (AI-Assisted Edge-Case Test): Add your AI-generated stale-version & Entity-DTO separation test below!
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class JpaParkingSpotRepositoryTest {

    private static ParkingSpotRepository repository;

    @BeforeAll
    static void initJpa() {
        EntityManagerFactory emf = JpaUtil.getEntityManagerFactory();
        assertNotNull(emf);
        assertTrue(emf.isOpen());
        repository = new JpaParkingSpotRepository();
    }

    @AfterAll
    static void closeJpa() {
        JpaUtil.shutdown();
    }

    @BeforeEach
    void resetRowsWithEntityManager() {
        // Uses EntityManager directly so test01-test03 can run even before TODO 4b is implemented
        try (EntityManager em = JpaUtil.createEntityManager()) {
            em.getTransaction().begin();
            em.createQuery("UPDATE ParkingSpotEntity p SET p.status = 'AVAILABLE', p.reservedBy = NULL, p.version = 1")
                    .executeUpdate();
            em.getTransaction().commit();
        }
    }

    @Test
    @Order(1)
    void test01_entityManagerFactoryAndSchemaValidationPass() {
        try (EntityManager em = JpaUtil.createEntityManager()) {
            ParkingSpotEntity a01 = em.find(ParkingSpotEntity.class, "A-01");
            assertNotNull(a01, "Hibernate should load row A-01 from MySQL parking_spots");
            assertEquals("ZONE_A", a01.getZoneName());
            assertEquals("AVAILABLE", a01.getStatus());
            assertEquals(1, a01.getVersion());
        }
    }

    @Test
    @Order(2)
    void test02_findByZoneAndFindByIdWithJpql() throws Exception {
        List<ParkingSpotDTO> zoneASpots = repository.findByZone("ZONE_A");
        assertEquals(3, zoneASpots.size(), "ZONE_A must return 3 ParkingSpotDTO records");
        assertEquals("A-01", zoneASpots.get(0).spotId());
        assertEquals("A-02", zoneASpots.get(1).spotId());
        assertEquals("A-03", zoneASpots.get(2).spotId());

        Optional<ParkingSpotDTO> ev01 = repository.findById("EV-01");
        assertTrue(ev01.isPresent(), "findById('EV-01') should return a DTO");
        assertEquals("ZONE_EV", ev01.get().zoneName());
        assertEquals(1, ev01.get().version());

        assertTrue(repository.findById("NON-EXISTENT").isEmpty(),
                "findById for unknown spot must return Optional.empty()");
    }

    @Test
    @Order(3)
    void test03_reserveSpotUsesJpaOptimisticLockingAndTransaction() throws Exception {
        // 1. Single reservation increments @Version from 1 -> 2
        Optional<ParkingSpotDTO> first = repository.reserveSpot("A-01", "S-1001", 1);
        assertTrue(first.isPresent(), "Initial reservation at version 1 must succeed");
        assertEquals("RESERVED", first.get().status());
        assertEquals("S-1001", first.get().reservedBy());
        assertEquals(2, first.get().version(),
                "TODO 1a: @Version must increment version automatically from 1 to 2 on commit");

        // 2. Concurrent race test: 10 threads try to reserve A-02 at version 1 simultaneously
        int threads = 10;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        AtomicInteger winners = new AtomicInteger(0);
        AtomicInteger conflicts = new AtomicInteger(0);
        List<Throwable> unexpectedErrors = new ArrayList<>();

        try {
            for (int i = 0; i < threads; i++) {
                final String student = "S-RACE-" + i;
                pool.submit(() -> {
                    try {
                        ready.countDown();
                        start.await();
                        Optional<ParkingSpotDTO> res = repository.reserveSpot("A-02", student, 1);
                        if (res.isPresent()) {
                            winners.incrementAndGet();
                        } else {
                            conflicts.incrementAndGet();
                        }
                    } catch (Throwable t) {
                        synchronized (unexpectedErrors) {
                            unexpectedErrors.add(t);
                        }
                    } finally {
                        done.countDown();
                    }
                });
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();
            assertTrue(done.await(15, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }

        assertTrue(unexpectedErrors.isEmpty(), "Unexpected exception in JPA concurrency test: " + unexpectedErrors);
        assertEquals(1, winners.get(),
                "JPA @Version Optimistic Locking must allow exactly 1 winner out of 10 threads!");
        assertEquals(threads - 1, conflicts.get(),
                "Remaining 9 threads must catch OptimisticLockException/RollbackException and return Optional.empty()");
    }

    @Test
    @Order(4)
    void test04_releaseSpotAndBulkResetWork() throws Exception {
        Optional<ParkingSpotDTO> reserved = repository.reserveSpot("A-03", "S-4004", 1);
        assertTrue(reserved.isPresent());
        assertEquals(2, reserved.get().version());

        // Unauthorized student cannot release
        assertTrue(repository.releaseSpot("A-03", "INTRUDER").isEmpty(),
                "Release by another student must return Optional.empty()");

        // Owner releases cleanly -> version increments 2 -> 3
        Optional<ParkingSpotDTO> released = repository.releaseSpot("A-03", "S-4004");
        assertTrue(released.isPresent(), "Owner release must succeed");
        assertEquals("AVAILABLE", released.get().status());
        assertNull(released.get().reservedBy());
        assertEquals(3, released.get().version());

        // Bulk JPQL reset restores version = 1 and AVAILABLE across all spots
        repository.resetAllSpotsForTesting();
        Optional<ParkingSpotDTO> resetA03 = repository.findById("A-03");
        assertTrue(resetA03.isPresent());
        assertEquals("AVAILABLE", resetA03.get().status());
        assertEquals(1, resetA03.get().version());
    }

    @Test
    @Order(5)
    void test05_staleVersionAndEntityNonSerializableEnforced() throws Exception {
        // 1. Enforce Entity vs. DTO serialization boundary
        ParkingSpotEntity entity = new ParkingSpotEntity();
        assertFalse(entity instanceof Serializable,
                "ParkingSpotEntity must NOT implement Serializable (stays strictly inside parking-server)");

        ParkingSpotDTO sampleDto = new ParkingSpotDTO("EV-02", "ZONE_EV", "AVAILABLE", null, 1);
        assertTrue(sampleDto instanceof Serializable,
                "ParkingSpotDTO must implement Serializable for OCSF+ socket transport");

        // 2. Reserve EV-02 as S-1001 at version 1 -> becomes version 2
        Optional<ParkingSpotDTO> reserved = repository.reserveSpot("EV-02", "S-1001", 1);
        assertTrue(reserved.isPresent(), "Initial reservation of EV-02 at version 1 must succeed");
        assertEquals("RESERVED", reserved.get().status());
        assertEquals("S-1001", reserved.get().reservedBy());
        assertEquals(2, reserved.get().version(), "Reservation must increment @Version from 1 to 2");

        // 3. Release EV-02 as S-1001 -> becomes version 3
        Optional<ParkingSpotDTO> released = repository.releaseSpot("EV-02", "S-1001");
        assertTrue(released.isPresent(), "Owner release of EV-02 must succeed");
        assertEquals("AVAILABLE", released.get().status());
        assertNull(released.get().reservedBy());
        assertEquals(3, released.get().version(), "Release must increment @Version from 2 to 3");

        // 4. Stale-version reservation attempt (expectedVersion = 1 while DB is at version 3)
        Optional<ParkingSpotDTO> staleAttempt = repository.reserveSpot("EV-02", "S-2002", 1);
        assertTrue(staleAttempt.isEmpty(),
                "Reservation with stale expectedVersion=1 must be rejected with Optional.empty()");

        // 5. Verify database row remained untouched (AVAILABLE, version 3)
        Optional<ParkingSpotDTO> current = repository.findById("EV-02");
        assertTrue(current.isPresent(), "EV-02 must still exist in database");
        assertEquals("AVAILABLE", current.get().status(), "EV-02 status must remain AVAILABLE");
        assertNull(current.get().reservedBy(), "EV-02 reservedBy must remain null");
        assertEquals(3, current.get().version(), "EV-02 version must remain 3 after rejected stale attempt");
    }
}
