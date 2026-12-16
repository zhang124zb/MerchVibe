package com.guangxu.studio.release.core;

import com.fasterxml.jackson.core.type.TypeReference;
import com.guangxu.studio.release.core.ReleaseCommerce.Prices;
import java.util.Objects;
import java.util.Optional;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import static com.guangxu.studio.release.core.ReleaseInput.conflict;

@Service
@Profile("release")
class ReleaseSkillPricing {
    private static final TypeReference<Prices> PRICES = new TypeReference<>() {};

    private final JdbcTemplate db;
    private final ReleaseJson json;

    ReleaseSkillPricing(JdbcTemplate db, ReleaseJson json) {
        this.db = db;
        this.json = json;
    }

    record Pricing(int revision, Prices prices) {}
    record State(Pricing published, Pricing draft) {}

    Optional<Pricing> published(Prices defaults) {
        return Optional.ofNullable(db.queryForObject("""
            select published_revision, published_prices
            from studio_commerce_skill_pricing where singleton
            """, (row, index) -> {
                int revision = row.getInt("published_revision");
                return revision == 0 ? null : new Pricing(revision, decode(row.getString("published_prices"), defaults));
            }));
    }

    State current(Prices defaults) {
        return read(defaults, false);
    }

    State lockCurrent(Prices defaults, int expectedPublished, Integer expectedDraft) {
        State state = read(defaults, true);
        Integer actualDraft = state.draft() == null ? null : state.draft().revision();
        if (state.published().revision() != expectedPublished || !Objects.equals(actualDraft, expectedDraft)) {
            throw conflict("SKILL_PRICING_VERSION_CONFLICT", "技能费用配置已更新，请重新加载后再操作");
        }
        return state;
    }

    State saveDraft(State current, Prices prices) {
        int previous = current.draft() == null ? current.published().revision() : current.draft().revision();
        Pricing draft = new Pricing(Math.incrementExact(previous), prices);
        db.update("""
            update studio_commerce_skill_pricing set draft_revision = ?, draft_prices = cast(? as jsonb)
            where singleton
            """, draft.revision(), json.encode(prices));
        return new State(current.published(), draft);
    }

    State publish(State current) {
        Pricing draft = current.draft();
        if (draft == null) throw conflict("SKILL_PRICING_DRAFT_REQUIRED", "请先保存技能费用草稿");
        db.update("""
            update studio_commerce_skill_pricing
            set published_revision = draft_revision, published_prices = draft_prices, draft_revision = null, draft_prices = null
            where singleton
            """);
        return new State(draft, null);
    }

    private State read(Prices defaults, boolean lock) {
        String sql = """
            select published_revision, published_prices, draft_revision, draft_prices
            from studio_commerce_skill_pricing where singleton
            """;
        return db.queryForObject(lock ? sql + "for update" : sql, (row, index) -> {
            int revision = row.getInt("published_revision");
            Prices active = revision == 0 ? defaults : decode(row.getString("published_prices"), defaults);
            Integer draftRevision = row.getObject("draft_revision", Integer.class);
            Pricing draft = draftRevision == null ? null : new Pricing(draftRevision, decode(row.getString("draft_prices"), defaults));
            return new State(new Pricing(revision, active), draft);
        });
    }

    private Prices decode(String value, Prices defaults) {
        return json.decode(value, PRICES).withVoiceoverDefault(defaults.voiceover());
    }
}
