package dev.settle.core.paymentswitch;

import java.net.URI;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** The routing table: which participant banks exist and where to reach them. */
@Component
public class ParticipantRegistry {

    private static final RowMapper<Participant> PARTICIPANT = (rs, row) ->
            new Participant(rs.getString("code"), rs.getString("name"), URI.create(rs.getString("base_url")));

    private final JdbcClient jdbc;
    private final SwitchProperties properties;

    public ParticipantRegistry(JdbcClient jdbc, SwitchProperties properties) {
        this.jdbc = jdbc;
        this.properties = properties;
    }

    /** Inserts or updates every configured participant. Safe to run on every start-up. */
    public List<Participant> syncFromConfiguration() {
        for (SwitchProperties.ParticipantConfig config : properties.participants()) {
            upsert(config.code(), config.name(), config.baseUrl());
        }
        return all();
    }

    public void upsert(String code, String name, String baseUrl) {
        jdbc.sql("""
                        INSERT INTO participant (code, name, base_url) VALUES (:code, :name, :url)
                        ON CONFLICT (code) DO UPDATE
                           SET name = EXCLUDED.name, base_url = EXCLUDED.base_url, updated_at = now()
                         WHERE participant.name IS DISTINCT FROM EXCLUDED.name
                            OR participant.base_url IS DISTINCT FROM EXCLUDED.base_url
                        """)
                .param("code", code)
                .param("name", name == null ? code : name)
                .param("url", baseUrl)
                .update();
    }

    public Optional<Participant> find(String code) {
        return jdbc.sql("SELECT code, name, base_url FROM participant WHERE code = ?")
                .param(code).query(PARTICIPANT).optional();
    }

    public List<Participant> all() {
        return jdbc.sql("SELECT code, name, base_url FROM participant ORDER BY code").query(PARTICIPANT).list();
    }

    public String ownBankCode() {
        return properties.bankCode();
    }
}
