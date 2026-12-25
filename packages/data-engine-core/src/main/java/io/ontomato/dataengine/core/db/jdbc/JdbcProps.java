package io.ontomato.dataengine.core.db.jdbc;

import org.springframework.boot.context.properties.ConfigurationProperties;

import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@NoArgsConstructor
@ConfigurationProperties(prefix = "ontomato.data-engine.jdbc")
public class JdbcProps {

    /** PostgreSQL connection URL, e.g. jdbc:postgresql://127.0.0.1:5432/ontoplato_engine */
    String url;

    String username;

    String password;

    /** Default org.postgresql.Driver */
    String driverClassName = "org.postgresql.Driver";

    /** Relational storage backend: "postgres" or "onn-core". */
    String backend = "postgres";

    /** ONN-Core managed SQLite database name when backend is "onn-core". */
    String onnDbName = "ontoplato_engine";

    /** ONN-Core gRPC target when backend is "onn-core". */
    String onnTarget = "127.0.0.1:19090";

    /** Optional ONN-Core gateway token. */
    String onnGatewayToken = "";

    /** Initialization data directory (initdatas/*.json under classpath) */
    String initDataDir = "./initdatas";

    /** Check the super admin on every service start and initialize it if absent */
    boolean initAdmin = true;

    public boolean isOnnCore() {
        return backend != null && "onn-core".equalsIgnoreCase(backend.trim());
    }

}
