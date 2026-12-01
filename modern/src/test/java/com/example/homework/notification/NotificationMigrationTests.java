package com.example.homework.notification;

import java.sql.DriverManager;
import java.util.UUID;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.*;

class NotificationMigrationTests {

    @Test
    void v2UpgradesAnExistingV1DatabaseAndResetsHistory() throws Exception {
        String url = "jdbc:h2:mem:migration-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        Flyway.configure().dataSource(url, "sa", "").target("1").load().migrate();
        try (var connection = DriverManager.getConnection(url, "sa", "");
             var sql = connection.createStatement()) {
            sql.executeUpdate("""
                    insert into notification(type,target,payload,status,failure_count,dispatch_count,blocked,
                        message,created_at,updated_at)
                    values ('EMAIL','buyer','hello','SENT',0,1,false,'SENT',current_timestamp,current_timestamp)
                    """);
        }
        Flyway flyway = Flyway.configure().dataSource(url, "sa", "").load();
        assertThat(flyway.migrate().migrationsExecuted).isEqualTo(1);
        flyway.validate();
        try (var connection = DriverManager.getConnection(url, "sa", "");
             var sql = connection.createStatement()) {
            try (var rows = sql.executeQuery("select count(*) from notification")) {
                rows.next();
                assertThat(rows.getLong(1)).isZero();
            }
            sql.executeUpdate("""
                    insert into notification(type,target,payload,hash) values ('EMAIL','buyer','hello','abc')
                    """);
            try (var rows = sql.executeQuery("select id from notification")) {
                rows.next();
                assertThat(rows.getObject(1, UUID.class).version()).isEqualTo(7);
            }
            assertThatThrownBy(() -> sql.executeUpdate("""
                    insert into notification(type,target,payload,hash) values ('SMS','other','hello','abc')
                    """)).isInstanceOf(java.sql.SQLException.class);
            assertThatThrownBy(() -> sql.executeUpdate("""
                    insert into notification(type,target,payload,hash) values ('UNKNOWN','other','hello','def')
                    """)).isInstanceOf(java.sql.SQLException.class);
            sql.executeUpdate("""
                    insert into notification_transaction(notification_id,status,blocked,message,created_at,updated_at)
                    select id,'NEW',false,'START',current_timestamp,current_timestamp from notification
                    """);
            try (var rows = sql.executeQuery("select id from notification_transaction")) {
                rows.next();
                assertThat(rows.getObject(1, UUID.class).version()).isEqualTo(7);
            }
            try (var rows = sql.executeQuery("""
                    select count(*) from information_schema.columns
                    where table_name = 'NOTIFICATION_TRANSACTION' and column_name = 'ATTEMPT_ORDER'
                    """)) {
                rows.next();
                assertThat(rows.getInt(1)).isZero();
            }
            assertThatThrownBy(() -> sql.executeUpdate("""
                    insert into notification_transaction(notification_id,status,blocked,message,created_at,updated_at)
                    values (random_uuid(7),'NEW',false,'START',current_timestamp,current_timestamp)
                    """)).isInstanceOf(java.sql.SQLException.class);
        }
    }
}
