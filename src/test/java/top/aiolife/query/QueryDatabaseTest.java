package top.aiolife.query;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;

class QueryDatabaseTest {
    @Test void uriKeepsEscapedCredentialsOutOfJdbcUrlAndAppliesDriverLimits() {
        var data = QueryDatabase.postgres(
                "postgresql://read%3Aonly:p%40ss%3A%2F+%25@localhost:15432/life%20test?sslmode=verify-full&sslrootcert=%2Fca.pem");
        assertEquals("read:only", data.getUser());
        assertEquals("p@ss:/+%", data.getPassword());
        assertEquals("life test", data.getDatabaseName());
        assertEquals(15432, data.getPortNumbers()[0]);
        assertEquals("verify-full", data.getSslMode());
        assertEquals("/ca.pem", data.getSslRootCert());
        assertFalse(data.getUrl().contains("password"));
        assertTrue(data.getReadOnly());
        assertTrue(data.getSocketTimeout() > 0);
        assertEquals(2 * QueryExecutor.MAX_BYTES, Integer.parseInt(data.getMaxResultBuffer()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "postgresql://localhost/life", "postgresql://user:secret@localhost",
            "postgresql://user:secret@localhost/db?sslmode=unknown",
            "postgresql://user:secret@localhost/db?sslmode=require&sslmode=disable",
            "postgresql://user:secret@localhost/db?user=other",
            "postgresql://user:secret@localhost:99999/db", "postgresql://user:secret%@localhost/db",
            "jdbc:postgresql://user:secret@localhost/db", "postgresql://user:secret@localhost/db#fragment"})
    void rejectsInvalidConfigurationWithoutEchoingCredentials(String value) {
        var failure = assertThrows(IllegalArgumentException.class, () -> QueryDatabase.postgres(value));
        assertFalse(failure.getMessage().contains("secret"));
        assertNull(failure.getCause());
    }
}
