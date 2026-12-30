package ym.glance;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ym.glance.config.ConfigLoader;
import ym.glance.config.GlanceConfig;
import ym.glance.model.AnalyticsModels;
import ym.glance.service.PlanImporter;
import ym.glance.storage.DatabaseManager;
import ym.glance.storage.MetricsRepository;
import ym.glance.storage.PlayerRepository;
import ym.glance.storage.RetentionRepository;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

class PlanImporterTest {

    @Test
    void importsPlanSchemaAndIsIdempotentOnSecondRun(@TempDir Path tempDir) throws Exception {
        Path planDb = tempDir.resolve("plan.db");
        long now = System.currentTimeMillis();
        UUID u1 = UUID.randomUUID();
        UUID u2 = UUID.randomUUID();

        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + planDb.toAbsolutePath());
             Statement st = c.createStatement()) {
            st.execute("CREATE TABLE plan_users (id INTEGER PRIMARY KEY, uuid TEXT, registered BIGINT, name TEXT)");
            st.execute("CREATE TABLE plan_worlds (id INTEGER PRIMARY KEY, world_name TEXT)");
            st.execute("CREATE TABLE plan_sessions (id INTEGER PRIMARY KEY, user_id INTEGER, server_id INTEGER, session_start BIGINT, session_end BIGINT, mob_kills INTEGER, deaths INTEGER, afk_time BIGINT)");
            st.execute("CREATE TABLE plan_world_times (id INTEGER PRIMARY KEY, user_id INTEGER, world_id INTEGER, server_id INTEGER, session_id INTEGER, survival_time BIGINT, creative_time BIGINT, adventure_time BIGINT, spectator_time BIGINT)");
            st.execute("CREATE TABLE plan_tps (id INTEGER PRIMARY KEY, server_id INTEGER, date BIGINT, tps DOUBLE, players_online INTEGER, cpu_usage DOUBLE, ram_usage BIGINT, entities INTEGER, chunks_loaded INTEGER, free_disk_space BIGINT, mspt_average DOUBLE)");

            st.execute("INSERT INTO plan_worlds VALUES (1, 'world'), (2, 'world_nether')");
            st.execute("INSERT INTO plan_users VALUES (1, '" + u1 + "', " + (now - 5L * 86_400_000L) + ", 'VeteranOne')");
            st.execute("INSERT INTO plan_users VALUES (2, '" + u2 + "', " + (now - 2L * 86_400_000L) + ", 'NewbieTwo')");
            // 老玩家有一条 120 天前超出窗口的旧会话 + 一条 1 天前窗口内会话
            st.execute("INSERT INTO plan_sessions VALUES (1, 1, 1, " + (now - 120L * 86_400_000L) + ", " + (now - 120L * 86_400_000L + 3_600_000L) + ", 0, 0, 600000)");
            st.execute("INSERT INTO plan_sessions VALUES (2, 1, 1, " + (now - 86_400_000L) + ", " + (now - 86_400_000L + 1_800_000L) + ", 0, 0, 0)");
            st.execute("INSERT INTO plan_sessions VALUES (3, 2, 1, " + (now - 86_400_000L) + ", " + (now - 86_400_000L + 1_200_000L) + ", 0, 0, 0)");
            st.execute("INSERT INTO plan_world_times VALUES (1, 1, 2, 1, 2, 1800000, 0, 0, 0)");
            st.execute("INSERT INTO plan_tps VALUES (1, 1, " + (now - 3_600_000L) + ", 19.8, 12, 24.5, 4096, 800, 1200, 20000, NULL)");
            st.execute("INSERT INTO plan_tps VALUES (2, 1, " + (now - 1_800_000L) + ", -1.0, 15, 30.0, 4500, 900, 1300, 20000, 22.4)");
        }

        GlanceConfig cfg = new ConfigLoader(tempDir).load().config();
        Logger log = Logger.getLogger("PlanImporterTest");
        DatabaseManager db = new DatabaseManager(tempDir, cfg.storage(), log);
        db.initialize();
        try {
            PlayerRepository playerRepo = new PlayerRepository(db);
            MetricsRepository metricsRepo = new MetricsRepository(db);
            PlanImporter importer = new PlanImporter(db, metricsRepo, log);

            PlanImporter.ImportResult first = importer.importFromSqliteAsync(planDb, cfg).join();
            assertFalse(first.alreadyUpToDate());
            assertEquals(2, first.playersMerged());
            assertEquals(2, first.sessionsImported()); // 窗口内 2 条，120 天前的那条计入玩家总时长但不塞进近期会话表
            assertEquals(2, first.samplesImported());
            assertTrue(first.daysRolledUp() >= 1);

            PlayerRepository.StoredPlayerRow p1 = playerRepo.findByUuid(u1);
            assertNotNull(p1);
            assertEquals(5_400_000L, p1.totalPlayMs()); // 3600s + 1800s 完整累计
            assertEquals(600_000L, p1.totalAfkMs());
            assertEquals(2, p1.sessionCount());
            assertEquals("world_nether", p1.lastWorld());

            // 二次重跑必须严格幂等，不重复累加
            PlanImporter.ImportResult second = importer.importFromSqliteAsync(planDb, cfg).join();
            assertTrue(second.alreadyUpToDate());
            assertEquals(0, second.playersMerged());
            assertEquals(0, second.sessionsImported());
            assertEquals(0, second.samplesImported());
            assertEquals(5_400_000L, playerRepo.findByUuid(u1).totalPlayMs());
        } finally {
            db.shutdownWithFinalFlush(null);
        }
    }

    @Test
    void importsRealCloudPlanDbWhenProvided(@TempDir Path tempDir) throws Exception {
        String realPath = System.getProperty("glance.test.planDb");
        if (realPath == null || realPath.isBlank() || !Files.isRegularFile(Path.of(realPath))) {
            return;
        }
        GlanceConfig cfg = new ConfigLoader(tempDir).load().config();
        Logger log = Logger.getLogger("PlanImporterRealTest");
        DatabaseManager db = new DatabaseManager(tempDir, cfg.storage(), log);
        db.initialize();
        try {
            PlayerRepository playerRepo = new PlayerRepository(db);
            MetricsRepository metricsRepo = new MetricsRepository(db);
            RetentionRepository retentionRepo = new RetentionRepository(db);
            PlanImporter importer = new PlanImporter(db, metricsRepo, log);

            PlanImporter.ImportResult first = importer.importFromSqliteAsync(Path.of(realPath), cfg).join();
            System.out.println("REAL_PLAN_IMPORT_1=" + first);
            assertTrue(first.playersMerged() >= 900);
            assertTrue(first.sessionsImported() > 0);
            assertTrue(first.samplesImported() > 0);
            assertTrue(playerRepo.countTotalPlayers() >= 900);

            AnalyticsModels.RetentionReport retention = retentionRepo.computeRetentionReport(14, cfg.server().timezone());
            System.out.println("REAL_RETENTION_14D=new:" + retention.newPlayersTotal()
                    + ",d1:" + retention.day1RetentionRate() + "%,d7:" + retention.day7RetentionRate()
                    + "%,active7d:" + retention.activePlayers7d());

            PlanImporter.ImportResult second = importer.importFromSqliteAsync(Path.of(realPath), cfg).join();
            System.out.println("REAL_PLAN_IMPORT_2=" + second);
            assertTrue(second.alreadyUpToDate());
        } finally {
            db.shutdownWithFinalFlush(null);
        }
    }
}
