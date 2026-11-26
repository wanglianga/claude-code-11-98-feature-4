package com.example.fabdispatch.recert;

import com.example.fabdispatch.auth.AuthService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.CommandLineRunner;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 再认证域的幂等参考数据：设备工程师账号、两台测试台、一批验证片库存。
 * 独立于 {@link com.example.fabdispatch.seed.DataSeeder} 的“已有用户即跳过”，
 * 因此即使是旧库升级（已存在账号）也会补齐这些新参考数据。
 */
@Component
@Order(20)
public class RecertReferenceSeeder implements CommandLineRunner {

    private static final Logger log = LoggerFactory.getLogger(RecertReferenceSeeder.class);

    private final JdbcTemplate jdbc;
    private final AuthService authService;

    public RecertReferenceSeeder(JdbcTemplate jdbc, AuthService authService) {
        this.jdbc = jdbc;
        this.authService = authService;
    }

    @Override
    public void run(String... args) {
        ensureEngineer();
        ensureBenches();
        ensureWaferStock();
    }

    private void ensureEngineer() {
        Long n = jdbc.queryForObject("SELECT count(*) FROM app_user WHERE username='engineer'", Long.class);
        if (n != null && n > 0) {
            return;
        }
        jdbc.update("INSERT INTO app_user(username, password_hash, display_name, role, actor_no) " +
                        "VALUES (?,?,?,?,?)",
                "engineer", authService.encode("engineer123"), "郑设备工程师", "ENGINEER", "ACT-ENG");
        log.info("已写入设备工程师账号 engineer/engineer123 (ENGINEER)");
    }

    private void ensureBenches() {
        bench("TB-01", "1号验证测试台(3片/15分钟)", 3, 15);
        bench("TB-02", "2号验证测试台(3片/15分钟)", 3, 15);
    }

    private void bench(String no, String name, int slots, int minutes) {
        jdbc.update("INSERT INTO test_bench(bench_no, name, capacity_slots, round_minutes) " +
                "VALUES (?,?,?,?) ON CONFLICT (bench_no) DO NOTHING", no, name, slots, minutes);
    }

    private void ensureWaferStock() {
        Long n = jdbc.queryForObject("SELECT count(*) FROM verify_wafer", Long.class);
        if (n != null && n > 0) {
            return;
        }
        // 12 片固定编号验证片，足够手工走查并行/逐片/失败重测
        for (int i = 1; i <= 12; i++) {
            String no = String.format("VP-STD-%03d", i);
            jdbc.update("INSERT INTO verify_wafer(wafer_no, wafer_type, status) " +
                    "VALUES (?, 'VP-STD', 'IN_STOCK') ON CONFLICT (wafer_no) DO NOTHING", no);
        }
        log.info("已写入 12 片验证片库存 VP-STD-001..012");
    }
}
