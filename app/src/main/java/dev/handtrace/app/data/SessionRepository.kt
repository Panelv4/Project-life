package dev.handtrace.app.data

import android.content.Context
import dev.handtrace.core.recording.DatasetExporter
import dev.handtrace.core.recording.FrameRecord
import dev.handtrace.core.recording.SessionDataset
import dev.handtrace.core.recording.SessionMetadata
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Reads and writes recorded sessions. Frame data lives in append-only JSONL files; the database
 * only stores the index/metadata, which keeps queries cheap and recordings crash-safe.
 */
class SessionRepository(
    private val context: Context,
    private val dao: SessionDao,
) {
    val sessions: Flow<List<SessionEntity>> = dao.observeAll()

    suspend fun all(): List<SessionEntity> = dao.all()

    suspend fun byId(id: String): SessionEntity? = dao.byId(id)

    suspend fun frames(session: SessionEntity): List<FrameRecord> = withContext(Dispatchers.IO) {
        val file = File(session.framesPath)
        if (!file.exists()) return@withContext emptyList()
        file.useLines { lines -> lines.mapNotNull { DatasetExporter.frameFromJsonLine(it) }.toList() }
    }

    suspend fun dataset(session: SessionEntity): SessionDataset? = withContext(Dispatchers.IO) {
        val metadata: SessionMetadata = DatasetExporter.metadataFromJson(session.metadataJson) ?: return@withContext null
        val frames = frames(session)
        SessionDataset(metadata, frames)
    }

    /** Writes JSON + the three CSV files and returns them. */
    suspend fun export(session: SessionEntity): List<File> = withContext(Dispatchers.IO) {
        val dataset = dataset(session) ?: return@withContext emptyList()
        val directory = File(context.getExternalFilesDir(null) ?: context.filesDir, "handtrace-exports")
        DatasetExporter.writeAll(directory, dataset, baseName = session.name.ifBlank { session.id })
    }

    suspend fun delete(session: SessionEntity) = withContext(Dispatchers.IO) {
        runCatching { File(session.framesPath).delete() }
        dao.delete(session)
    }

    suspend fun rename(session: SessionEntity, name: String, description: String) = withContext(Dispatchers.IO) {
        val metadata = DatasetExporter.metadataFromJson(session.metadataJson)
        val updatedMetadata = metadata?.copy(name = name, description = description)
        dao.upsert(
            session.copy(
                name = name,
                description = description,
                metadataJson = updatedMetadata?.let { DatasetExporter.metadataToJson(it) } ?: session.metadataJson,
            ),
        )
    }

    fun exportDirectory(): File =
        File(context.getExternalFilesDir(null) ?: context.filesDir, "handtrace-exports").apply { mkdirs() }
}
