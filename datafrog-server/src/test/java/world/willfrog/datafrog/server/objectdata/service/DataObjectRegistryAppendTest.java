package world.willfrog.datafrog.server.objectdata.service;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import world.willfrog.datafrog.server.maintenance.SemanticIndexFailureCounter;
import world.willfrog.datafrog.server.objectdata.repo.BackfillDayMapper;
import world.willfrog.datafrog.server.objectdata.repo.CatalogRecordMapper;
import world.willfrog.datafrog.server.objectdata.repo.CatalogRecordRow;
import world.willfrog.datafrog.server.objectdata.repo.DataObjectMapper;
import world.willfrog.datafrog.server.objectdata.repo.DataObjectRow;
import world.willfrog.datafrog.server.objectdata.repo.DataObjectVersionMapper;
import world.willfrog.datafrog.server.objectdata.repo.DataObjectVersionRow;
import world.willfrog.datafrog.server.semanticindex.SemanticIndexService;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

class DataObjectRegistryAppendTest {

    private static final String OBJECT_ID = "ds_append01";
    private static final byte[] SEED_CSV =
            "trade_date,value\n2024-01-01,1\n".getBytes(StandardCharsets.UTF_8);
    private static final byte[] APPEND_ONE_ROW =
            "trade_date,value\n2024-01-02,2\n".getBytes(StandardCharsets.UTF_8);
    private static final byte[] APPEND_TWO_ROWS =
            "trade_date,value\n2024-01-03,3\n2024-01-04,4\n".getBytes(StandardCharsets.UTF_8);

    @TempDir
    Path tempDir;

    private ContentStorageService store;
    private FakeObjectMapper objectMapper;
    private FakeVersionMapper versionMapper;
    private ForUpdateTransactionManager transactionManager;
    private DataObjectRegistryService registry;

    @BeforeEach
    void setUp() {
        store = new ContentStorageService(tempDir.toString(), false);
        store.verifyDataRootVolume();
        ReentrantLock forUpdate = new ReentrantLock();
        objectMapper = new FakeObjectMapper(forUpdate, objectRow(""));
        versionMapper = new FakeVersionMapper();
        transactionManager = new ForUpdateTransactionManager(forUpdate, versionMapper);
        registry = new DataObjectRegistryService(
                objectMapper,
                versionMapper,
                new FakeCatalogMapper(),
                new QuietBackfillDayMapper(),
                mock(SemanticDefinitionService.class),
                store,
                mock(ConventionValidator.class),
                mock(SemanticIndexService.class),
                new SemanticIndexFailureCounter(),
                transactionManager);
    }

    @AfterEach
    void tearDown() {
        if (store != null) {
            store.closeRootConnection();
        }
    }

    @Test
    void parallelAppendWritesDistinctPartsAndSumsRowCount() throws Exception {
        ContentStorageService.PendingPart seed = store.writePendingPart(SEED_CSV);
        store.commitPart(OBJECT_ID + "/v1", seed, 1);
        versionMapper.setActive(activeVersion(1, OBJECT_ID + "/v1", 1, seed.rowCount()));

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Future<DataObjectRegistryService.CardView> first = pool.submit(() -> {
                start.await();
                return registry.append(OBJECT_ID, APPEND_ONE_ROW, "one");
            });
            Future<DataObjectRegistryService.CardView> second = pool.submit(() -> {
                start.await();
                return registry.append(OBJECT_ID, APPEND_TWO_ROWS, "two");
            });
            start.countDown();
            first.get(60, TimeUnit.SECONDS);
            second.get(60, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        List<String> parts = store.listPartFileNames(OBJECT_ID + "/v1");
        assertEquals(List.of("part-000001.parquet", "part-000002.parquet", "part-000003.parquet"), parts);
        DataObjectRegistryService.CardView card = registry.get(OBJECT_ID);
        assertEquals(seed.rowCount() + 1 + 2, card.rowCount());
    }

    @Test
    void appendThrowsWhenActiveVersionChangesBetweenPreviewAndLock() {
        ContentStorageService.PendingPart seed = store.writePendingPart(SEED_CSV);
        store.commitPart(OBJECT_ID + "/v1", seed, 1);
        versionMapper.setActive(activeVersion(1, OBJECT_ID + "/v1", 1, seed.rowCount()));
        versionMapper.setLockedOverride(activeVersion(2, OBJECT_ID + "/v2", 1, seed.rowCount()));

        assertThrows(ObjectStoreExceptions.ExpectedBaseSupersededException.class,
                () -> registry.append(OBJECT_ID, APPEND_ONE_ROW, "stale"));
        assertEquals(List.of("part-000001.parquet"), store.listPartFileNames(OBJECT_ID + "/v1"));
        assertEquals(List.of(), store.listPartFileNames(OBJECT_ID + "/v2"));
    }

    @Test
    void appendFailureAfterRenameDoesNotLeaveUnrecordedPart() {
        ContentStorageService.PendingPart seed = store.writePendingPart(SEED_CSV);
        store.commitPart(OBJECT_ID + "/v1", seed, 1);
        versionMapper.setActive(activeVersion(1, OBJECT_ID + "/v1", 1, seed.rowCount()));
        versionMapper.failAdvanceWatermark();

        assertThrows(IllegalStateException.class,
                () -> registry.append(OBJECT_ID, APPEND_ONE_ROW, "fail-after-rename"));
        assertEquals(List.of("part-000001.parquet"), store.listPartFileNames(OBJECT_ID + "/v1"));
        assertEquals(1, versionMapper.activePartCount());
    }

    @Test
    void parallelAppendFirstCommitFailureSecondSucceeds() throws Exception {
        ContentStorageService.PendingPart seed = store.writePendingPart(SEED_CSV);
        store.commitPart(OBJECT_ID + "/v1", seed, 1);
        versionMapper.setActive(activeVersion(1, OBJECT_ID + "/v1", 1, seed.rowCount()));
        transactionManager.failNextCommit();

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        int succeeded = 0;
        int failed = 0;
        try {
            Future<DataObjectRegistryService.CardView> first = pool.submit(() -> {
                start.await();
                return registry.append(OBJECT_ID, APPEND_ONE_ROW, "one");
            });
            Future<DataObjectRegistryService.CardView> second = pool.submit(() -> {
                start.await();
                return registry.append(OBJECT_ID, APPEND_TWO_ROWS, "two");
            });
            start.countDown();
            for (Future<DataObjectRegistryService.CardView> future : List.of(first, second)) {
                try {
                    future.get(60, TimeUnit.SECONDS);
                    succeeded++;
                } catch (java.util.concurrent.ExecutionException ex) {
                    failed++;
                    assertTrue(ex.getCause() instanceof org.springframework.transaction.TransactionSystemException
                            || ex.getCause() instanceof IllegalStateException);
                }
            }
        } finally {
            pool.shutdownNow();
        }

        assertEquals(1, succeeded);
        assertEquals(1, failed);
        List<String> parts = store.listPartFileNames(OBJECT_ID + "/v1");
        assertEquals(List.of("part-000001.parquet", "part-000002.parquet"), parts);
        assertEquals(2, versionMapper.activePartCount());
        DataObjectRegistryService.CardView card = registry.get(OBJECT_ID);
        assertTrue(card.rowCount() == seed.rowCount() + 1 || card.rowCount() == seed.rowCount() + 2);
    }

    @Test
    void appendCommitFailureDoesNotLeaveUnrecordedPart() {
        ContentStorageService.PendingPart seed = store.writePendingPart(SEED_CSV);
        store.commitPart(OBJECT_ID + "/v1", seed, 1);
        versionMapper.setActive(activeVersion(1, OBJECT_ID + "/v1", 1, seed.rowCount()));
        transactionManager.failNextCommit();

        assertThrows(org.springframework.transaction.TransactionSystemException.class,
                () -> registry.append(OBJECT_ID, APPEND_ONE_ROW, "commit-fail"));
        assertEquals(List.of("part-000001.parquet"), store.listPartFileNames(OBJECT_ID + "/v1"));
        assertEquals(1, versionMapper.activePartCount());
    }

    @Test
    void appendAdvancesCoverageEndForEpochMillisAndIgnoresNumericMetrics() {
        byte[] millisSeed = "trade_date,amount,vol\n1780243200000,1798732800000,20261231\n"
                .getBytes(StandardCharsets.UTF_8);
        byte[] millisAppend = "trade_date,amount,vol\n1782230400000,1798732800000,20261231\n"
                .getBytes(StandardCharsets.UTF_8);
        ContentStorageService.PendingPart seed = store.writePendingPart(millisSeed);
        store.commitPart(OBJECT_ID + "/v1", seed, 1);
        versionMapper.setActive(new DataObjectVersionRow(
                OBJECT_ID, 1, "", null, "2026-06-01", OBJECT_ID + "/v1", 1, "[]",
                seed.rowCount(), "2026-06-01", "checksum", null, null, "ACTIVE", 1L, 1L, null));

        DataObjectRegistryService.CardView afterMillis = registry.append(OBJECT_ID, millisAppend, "millis-append");
        assertEquals("2026-06-24", afterMillis.coverageEnd());
    }

    @Test
    void appendAdvancesCoverageEndForCompactDateAndIgnoresNumericMetrics() {
        byte[] compactSeed = "end_date,amount,vol\n20260331,1798732800000,20261231\n"
                .getBytes(StandardCharsets.UTF_8);
        byte[] compactAppend = "end_date,amount,vol\n20260630,1798732800000,20261231\n"
                .getBytes(StandardCharsets.UTF_8);
        ContentStorageService.PendingPart seed = store.writePendingPart(compactSeed);
        store.commitPart(OBJECT_ID + "/v1", seed, 1);
        versionMapper.setActive(new DataObjectVersionRow(
                OBJECT_ID, 1, "", null, "2026-03-31", OBJECT_ID + "/v1", 1, "[]",
                seed.rowCount(), "2026-03-31", "checksum", null, null, "ACTIVE", 1L, 1L, null));

        DataObjectRegistryService.CardView afterCompact = registry.append(OBJECT_ID, compactAppend, "compact-append");
        assertEquals("2026-06-30", afterCompact.coverageEnd());
    }

    @Test
    void appendWithOnlyNumericLookalikesDoesNotAdvanceCoverageEnd() {
        byte[] numericSeed = "amount,vol\n1780243200000,20260601\n".getBytes(StandardCharsets.UTF_8);
        byte[] numericAppend = "amount,vol\n1798732800000,20261231\n".getBytes(StandardCharsets.UTF_8);
        ContentStorageService.PendingPart seed = store.writePendingPart(numericSeed);
        store.commitPart(OBJECT_ID + "/v1", seed, 1);
        versionMapper.setActive(new DataObjectVersionRow(
                OBJECT_ID, 1, "", null, "2026-06-01", OBJECT_ID + "/v1", 1, "[]",
                seed.rowCount(), "2026-06-01", "checksum", null, null, "ACTIVE", 1L, 1L, null));

        DataObjectRegistryService.CardView afterNumeric = registry.append(OBJECT_ID, numericAppend, "numeric-only");
        assertEquals("2026-06-01", afterNumeric.coverageEnd());
    }

    private static DataObjectRow objectRow(String genTask) {
        return new DataObjectRow(
                OBJECT_ID, "append-object", "parallel append fixture", "user", "owner-1", "private",
                "[]", "cn-equity", "daily", "fetch", genTask, "[]", "[\"trade_date\"]", "[]",
                null, null, 1, "csv", "none", "ACTIVE", 1L, 1L, null, null, null);
    }

    private static DataObjectVersionRow activeVersion(int version, String contentPath, int partCount, long rowCount) {
        return new DataObjectVersionRow(
                OBJECT_ID, version, "", null, "2024-01-01", contentPath, partCount, "[]",
                rowCount, "2024-01-01", "checksum", null, null, "ACTIVE", 1L, 1L, null);
    }

    /**
     * 用 ReentrantLock 模拟 PostgreSQL 对象行 FOR UPDATE：lockById 加锁，事务提交或回滚时解锁。
     */
    private static final class ForUpdateTransactionManager implements PlatformTransactionManager {
        private final ReentrantLock forUpdate;
        private final FakeVersionMapper versionMapper;
        private boolean failNextCommit;

        private ForUpdateTransactionManager(ReentrantLock forUpdate, FakeVersionMapper versionMapper) {
            this.forUpdate = forUpdate;
            this.versionMapper = versionMapper;
        }

        void failNextCommit() {
            this.failNextCommit = true;
        }

        @Override
        public synchronized TransactionStatus getTransaction(TransactionDefinition definition) throws TransactionException {
            if (failNextCommit) {
                versionMapper.snapshot();
            }
            return new SimpleTransactionStatus();
        }

        @Override
        public synchronized void commit(TransactionStatus status) throws TransactionException {
            if (failNextCommit) {
                failNextCommit = false;
                versionMapper.restoreSnapshot();
                release();
                throw new org.springframework.transaction.TransactionSystemException(
                        "commit failed after rename");
            }
            versionMapper.clearSnapshot();
            release();
        }

        @Override
        public void rollback(TransactionStatus status) throws TransactionException {
            versionMapper.restoreSnapshot();
            release();
        }

        private void release() {
            if (forUpdate.isHeldByCurrentThread()) {
                forUpdate.unlock();
            }
        }
    }

    private static final class FakeObjectMapper implements DataObjectMapper {
        private final ReentrantLock forUpdate;
        private final DataObjectRow row;

        private FakeObjectMapper(ReentrantLock forUpdate, DataObjectRow row) {
            this.forUpdate = forUpdate;
            this.row = row;
        }

        @Override
        public DataObjectRow getById(String id) {
            return row.id().equals(id) ? row : null;
        }

        @Override
        public DataObjectRow lockById(String id) {
            forUpdate.lock();
            return getById(id);
        }

        @Override
        public int insert(DataObjectRow o) {
            throw unused();
        }

        @Override
        public int markDeleted(String id, long now) {
            throw unused();
        }

        @Override
        public int updateCurrentVersion(String id, int version, long now) {
            throw unused();
        }

        @Override
        public List<DataObjectRow> listActive(int limit, int offset) {
            throw unused();
        }

        @Override
        public List<DataObjectRow> listAllActive(int limit, int offset) {
            throw unused();
        }

        @Override
        public List<DataObjectRow> listFiltered(ListFilters f, Integer limit, int offset) {
            throw unused();
        }

        @Override
        public long countFiltered(ListFilters f) {
            throw unused();
        }

        @Override
        public List<DataObjectRow> listDeleted(int limit, int offset) {
            throw unused();
        }

        @Override
        public long countActive() {
            throw unused();
        }

        @Override
        public long countAllActive() {
            throw unused();
        }

        @Override
        public int updateVisibility(String id, String visibility, long now) {
            throw unused();
        }

        @Override
        public List<DataObjectRow> getByIds(List<String> ids) {
            throw unused();
        }

        @Override
        public List<DataObjectRow> listByGenTask(String genTask) {
            throw unused();
        }

        @Override
        public boolean tableExists() {
            throw unused();
        }
    }

    private static final class FakeVersionMapper implements DataObjectVersionMapper {
        private DataObjectVersionRow active;
        private DataObjectVersionRow lockedOverride;
        private DataObjectVersionRow snapshot;
        private int getActiveCount;
        private boolean failAdvanceWatermark;

        synchronized void snapshot() {
            this.snapshot = active;
        }

        synchronized void restoreSnapshot() {
            if (snapshot != null) {
                this.active = snapshot;
            }
        }

        synchronized void clearSnapshot() {
            this.snapshot = null;
        }

        synchronized void failAdvanceWatermark() {
            this.failAdvanceWatermark = true;
        }

        synchronized int activePartCount() {
            return active == null ? 0 : active.partCount();
        }

        synchronized void setActive(DataObjectVersionRow row) {
            this.active = row;
        }

        synchronized void setLockedOverride(DataObjectVersionRow row) {
            this.lockedOverride = row;
        }

        @Override
        public synchronized DataObjectVersionRow getActive(String objectId) {
            int n = getActiveCount++;
            if (lockedOverride != null && n >= 1) {
                return matches(lockedOverride, objectId) ? lockedOverride : null;
            }
            return matches(active, objectId) ? active : null;
        }

        @Override
        public synchronized int advanceWatermark(String objectId, int version, String newPartChecksum,
                                                long rowCount, String coverageEnd, String contentChecksum,
                                                long now) {
            if (failAdvanceWatermark) {
                throw new IllegalStateException("submit failed after rename");
            }
            if (!matches(active, objectId) || active.version() != version || !"ACTIVE".equals(active.status())) {
                return 0;
            }
            active = new DataObjectVersionRow(
                    active.objectId(), active.version(), active.versionNote(), active.prevVersion(),
                    active.coverageStart(), active.contentPath(), active.partCount() + 1,
                    newPartChecksum, rowCount, coverageEnd, contentChecksum,
                    active.continuousCompleteDate(), active.hasGapAfterWatermark(),
                    active.status(), active.createdAt(), now, active.contentPurgedAt());
            return 1;
        }

        @Override
        public synchronized int updateContinuousComplete(String objectId, int version,
                                                         String continuousCompleteDate,
                                                         boolean hasGapAfterWatermark) {
            if (!matches(active, objectId) || active.version() != version) {
                return 0;
            }
            active = new DataObjectVersionRow(
                    active.objectId(), active.version(), active.versionNote(), active.prevVersion(),
                    active.coverageStart(), active.contentPath(), active.partCount(),
                    active.partChecksumsJson(), active.rowCount(), active.coverageEnd(),
                    active.contentChecksum(), continuousCompleteDate, hasGapAfterWatermark,
                    active.status(), active.createdAt(), active.watermarkUpdatedAt(),
                    active.contentPurgedAt());
            return 1;
        }

        @Override
        public DataObjectVersionRow get(String objectId, int version) {
            throw unused();
        }

        @Override
        public int insert(String objectId, int version, String versionNote, Integer prevVersion,
                          String coverageStart, String contentPath, long now) {
            throw unused();
        }

        @Override
        public List<DataObjectVersionRow> listByObject(String objectId) {
            throw unused();
        }

        @Override
        public int supersede(String objectId, int version) {
            throw unused();
        }

        @Override
        public int markContentPurged(String objectId, int version, long now) {
            throw unused();
        }

        @Override
        public boolean tableExists() {
            throw unused();
        }

        @Override
        public boolean catalogTableExists() {
            throw unused();
        }

        private static boolean matches(DataObjectVersionRow row, String objectId) {
            return row != null && row.objectId().equals(objectId);
        }
    }

    private static final class FakeCatalogMapper implements CatalogRecordMapper {
        @Override
        public int insert(String objectId, String action, String actor, String summary, long createdAt) {
            return 1;
        }

        @Override
        public List<CatalogRecordRow> listByObject(String objectId, int limit) {
            throw unused();
        }
    }

    private static final class QuietBackfillDayMapper implements BackfillDayMapper {
        @Override
        public boolean tableExists() {
            return false;
        }

        @Override
        public List<DayRow> listInCoverage(String generationTaskId, String coverageStart, String coverageEnd) {
            throw new AssertionError("append fixture must not query backfill days");
        }
    }

    private static UnsupportedOperationException unused() {
        return new UnsupportedOperationException("not used in this test");
    }
}
