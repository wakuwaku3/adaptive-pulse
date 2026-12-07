package io.github.wakuwaku3.adaptivepulse.mobile.store

import java.sql.DriverManager
import org.junit.Assert.assertEquals
import org.junit.Test

class UploadMarkerTest {
    @Test fun olderUploadCannotMarkNewerSnapshotAsUploaded() {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { db ->
            db.createStatement().use { statement ->
                statement.execute("CREATE TABLE daily_snapshot (date TEXT PRIMARY KEY, syncedAtMs INTEGER, uploadedAtMs INTEGER)")
                statement.execute("INSERT INTO daily_snapshot VALUES ('2026-12-08', 2, NULL)")
                val query = MARK_UPLOADED_QUERY.replace(":uploadedAtMs", "9")
                    .replace(":date", "'2026-12-08'").replace(":syncedAtMs", "1")
                assertEquals(0, statement.executeUpdate(query))
                val result = statement.executeQuery("SELECT uploadedAtMs FROM daily_snapshot")
                assertEquals(null, result.getObject(1))
                result.close()
                assertEquals(1, statement.executeUpdate(query.replace("= 1 AND", "= 2 AND")))
            }
        }
    }
}
