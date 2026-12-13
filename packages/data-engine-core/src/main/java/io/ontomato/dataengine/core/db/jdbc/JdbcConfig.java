package io.ontomato.dataengine.core.db.jdbc;

import io.ontomato.dataengine.service.sys.impl.SuperAdminSeedImpl;

import javax.sql.DataSource;

import io.onncore.client.OnnClient;
import io.ontomato.dataengine.core.db.onn.OnnCoreSqliteDataSource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

import com.zaxxer.hikari.HikariDataSource;
import org.springframework.context.annotation.PropertySource;

@Slf4j
@Configuration
@EnableConfigurationProperties(JdbcProps.class)
@PropertySource("classpath:datarag-core.properties")
public class JdbcConfig {

    @Bean(destroyMethod = "close")
    DataSource dataSource(JdbcProps props) {
        if (props.isOnnCore()) {
            String target = props.getOnnTarget() == null ? "" : props.getOnnTarget().trim();
            if (target.isEmpty() || target.contains("@") || target.chars().anyMatch(Character::isWhitespace)) {
                throw new IllegalArgumentException("Invalid ontomato.data-engine.jdbc.onn-target: " + target);
            }
            OnnClient.Builder builder = OnnClient.builder(target).plaintext(true);
            if (props.getOnnGatewayToken() != null && !props.getOnnGatewayToken().isBlank()) {
                builder.gatewayToken(props.getOnnGatewayToken().trim());
            }
            String dbName = (props.getOnnDbName() == null || props.getOnnDbName().isBlank())
                    ? "datarag" : props.getOnnDbName().trim();
            log.info(">>>DataEngine relational DataSource initialized via ONN-Core SQLite (db={}, target={})", dbName, target);
            return new OnnCoreSqliteDataSource(builder.build(), dbName, true);
        }
        HikariDataSource ds = new HikariDataSource();
        ds.setDriverClassName(props.getDriverClassName());
        ds.setJdbcUrl(props.getUrl());
        ds.setUsername(props.getUsername());
        ds.setPassword(props.getPassword());
        return ds;
    }

    @Bean
    JdbcTemplate jdbcTemplate(DataSource dataSource) {
        return new JdbcTemplate(dataSource);
    }

    @Bean("jdbcInitDb")
    InitDb initDb(JdbcProps props, JdbcTemplate jdbcTemplate, SuperAdminSeedImpl superAdminSeed) {
        return new InitDb(props, jdbcTemplate, superAdminSeed);
    }

}
