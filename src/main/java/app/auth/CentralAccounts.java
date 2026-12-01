package app.auth;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

final class CentralAccounts {
    private final AuthService auth;
    private final ObjectMapper json;
    private final Path file;
    private Map<String, Long> bindings;
    private Set<Long> managed;

    CentralAccounts(AuthService auth, ObjectMapper json, Path file) throws IOException {
        this.auth = auth;
        this.json = json;
        this.file = file;
        try {
            reload();
        } catch (SQLException exception) {
            throw new IOException("Cannot load centrally managed accounts", exception);
        }
    }

    synchronized Long boundAccount(String subject) throws SQLException {
        reload();
        return bindings.get(subject);
    }

    synchronized boolean managed(long userId) throws SQLException {
        reload();
        return managed.contains(userId);
    }

    private void reload() throws SQLException {
        try {
            Map<String, Long> current = file == null ? Map.of()
                    : json.readValue(file.toFile(), new TypeReference<Map<String, Long>>() {});
            if (current == null || current.entrySet().stream()
                    .anyMatch(entry -> entry.getKey().isBlank() || entry.getValue() == null || entry.getValue() <= 0)
                    || new HashSet<>(current.values()).size() != current.size()) {
                throw new IOException("Invalid centrally managed account binding");
            }
            if (!current.equals(bindings)) {
                managed = !auth.enabled() ? Set.of() : auth.rememberManaged(Set.copyOf(current.values()));
                bindings = Map.copyOf(current);
            }
        } catch (IOException exception) {
            throw new SQLException("Cannot read centrally managed account bindings", exception);
        }
    }
}
