package com.animo.data

import com.animo.data.model.Frame
import com.animo.data.model.Layer
import com.animo.data.model.Project
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

/**
 * Owns all project files under [rootDir] (app-private filesDir/projects/).
 * Every manifest write is atomic (temp file + rename) so a crash mid-write
 * can never corrupt a project — the old manifest survives.
 */
class ProjectStore(private val rootDir: File) {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }

    private fun projectDir(id: String) = File(rootDir, id)
    private fun manifestFile(id: String) = File(projectDir(id), "project.json")

    /** File a cel bitmap is stored in. Extension is nominal — decoder sniffs bytes. */
    fun celFile(projectId: String, celId: String): File =
        File(File(projectDir(projectId), "cels"), "$celId.webp")

    /** Decoded 16-bit PCM of the imported audio track. */
    fun pcmFile(projectId: String): File =
        File(File(projectDir(projectId), "audio"), "pcm.raw")

    /** Waveform peaks (one unsigned byte per window) for timeline display. */
    fun waveformFile(projectId: String): File =
        File(File(projectDir(projectId), "audio"), "waveform.bin")

    suspend fun deleteAudioFiles(projectId: String): Unit = withContext(Dispatchers.IO) {
        File(projectDir(projectId), "audio").deleteRecursively()
    }

    suspend fun list(): List<Project> = withContext(Dispatchers.IO) {
        val dirs = rootDir.listFiles { f -> f.isDirectory } ?: return@withContext emptyList()
        dirs.mapNotNull { dir ->
            runCatching {
                json.decodeFromString<Project>(File(dir, "project.json").readText())
            }.getOrNull() // a corrupt/foreign folder must never crash the browser
        }
    }

    suspend fun load(id: String): Project? = withContext(Dispatchers.IO) {
        runCatching {
            json.decodeFromString<Project>(manifestFile(id).readText())
        }.getOrNull()
    }

    suspend fun create(name: String, width: Int, height: Int, fps: Int): Project {
        val now = System.currentTimeMillis()
        val project = Project(
            id = UUID.randomUUID().toString(),
            name = name,
            width = width,
            height = height,
            fps = fps,
            createdAt = now,
            modifiedAt = now,
            layers = listOf(Layer(id = UUID.randomUUID().toString(), name = "Layer 1")),
            frames = listOf(Frame(id = UUID.randomUUID().toString()))
        )
        save(project)
        return project
    }

    suspend fun save(project: Project): Unit = withContext(Dispatchers.IO) {
        val dir = projectDir(project.id)
        dir.mkdirs()
        val target = manifestFile(project.id)
        val tmp = File(dir, "project.json.tmp")
        tmp.writeText(json.encodeToString(Project.serializer(), project))
        Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
    }

    suspend fun rename(id: String, newName: String) {
        val project = load(id) ?: return
        save(project.copy(name = newName, modifiedAt = System.currentTimeMillis()))
    }

    suspend fun delete(id: String): Unit = withContext(Dispatchers.IO) {
        projectDir(id).deleteRecursively()
    }

    /**
     * Deletes cel files not referenced by the manifest, plus stale temp files.
     * Safe ONLY when no undo history references them — i.e. at session load
     * (undo does not survive process death). Backstop for the deferred-delete
     * structural-undo design: a crash can leave orphans behind.
     */
    suspend fun deleteOrphanCels(project: Project): Unit = withContext(Dispatchers.IO) {
        val referenced = project.cels.values.toSet()
        val celsDir = File(projectDir(project.id), "cels")
        val files = celsDir.listFiles() ?: return@withContext
        for (f in files) {
            val base = f.name.substringBeforeLast('.')
            if (f.name.endsWith(".tmp") || base !in referenced) f.delete()
        }
    }
}
