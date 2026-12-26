package db.migration;

import java.sql.Statement;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

/**
 * Entities created on the way ({@code entity-create} steps).
 *
 * <ul>
 *   <li>{@code process_definitions.entity_creates}: what each step fills and the type version it
 *       seals against, pinned at deployment as {@code entity_binding} is.</li>
 *   <li>{@code entities.created_by_activity_id}: the step that created the entity, null when the
 *       completion of the instance did.</li>
 *   <li>An instance may now create several entities, so V46's one-entity-per-instance constraint
 *       narrows to the one its completion seals.</li>
 * </ul>
 *
 * <p>No row changes. A Java migration because the partial unique index is PostgreSQL only; on H2,
 * a development convenience, the completion check alone keeps the seal single.
 */
public class V51__entity_create_step extends BaseJavaMigration {

    @Override
    public void migrate(Context context) throws Exception {
        boolean postgres = context.getConnection().getMetaData().getDatabaseProductName()
                .toLowerCase(java.util.Locale.ROOT).contains("postgres");
        try (Statement statement = context.getConnection().createStatement()) {
            statement.execute("ALTER TABLE process_definitions ADD COLUMN entity_creates TEXT");
            statement.execute("ALTER TABLE entities ADD COLUMN created_by_activity_id VARCHAR(255)");
            statement.execute("ALTER TABLE entities DROP CONSTRAINT uk_entities_created_by");
            statement.execute("CREATE INDEX idx_entities_created_by ON entities (created_by_instance_id)");
            if (postgres) {
                statement.execute("CREATE UNIQUE INDEX uk_entities_sealed_by ON entities (created_by_instance_id)"
                        + " WHERE created_by_activity_id IS NULL");
            }
        }
    }
}
