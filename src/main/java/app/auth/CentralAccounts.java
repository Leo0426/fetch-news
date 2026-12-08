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
    private final String issuer;
    private Map<String, Long> bindings;

    CentralAccounts(AuthService auth, ObjectMapper json, Path file, String issuer) throws IOException {
        this.auth = auth;
        this.json = json;
        this.file = file;
        this.issuer = issuer;
        try {
            reload();
        } catch (SQLException exception) {
            throw new IOException("Cannot load centrally managed accounts", exception);
        }
    }

    synchronized Long boundAccount(String subject) throws SQLException {
        reload();
        if (!auth.enabled()) return null;
        Long manual = bindings.get(subject);
        Long automatic = issuer == null ? null : auth.centralBinding(issuer, subject);
        if (manual != null) {
            if (manual.equals(automatic)) return manual;
            return automatic == null && !auth.automaticallyBound(manual) ? manual : null;
        }
        return automatic != null && !bindings.containsValue(automatic) ? automatic : null;
    }

    synchronized Long loginAccount(String subject, String email, Role role, boolean enroll) throws SQLException {
        Long id = boundAccount(subject);
        if (id != null || !auth.enabled() || issuer == null || !enroll || role != Role.MEMBER
                || bindings.containsKey(subject)) return id;
        long member = auth.provisionMember(issuer, subject, email);
        return bindings.containsValue(member) ? null : member;
    }

    synchronized boolean managed(long userId) throws SQLException {
        reload();
        return auth.enabled() && auth.centrallyManaged(userId);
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
                if (auth.enabled()) auth.rememberManaged(Set.copyOf(current.values()));
                bindings = Map.copyOf(current);
            }
        } catch (IOException exception) {
            throw new SQLException("Cannot read centrally managed account bindings", exception);
        }
    }
}
