package com.cycleuser.assistant.llm

import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Where a search looks. Both hosts are queried anonymously, both are reachable
 * from mainland China, and neither needs an account.
 */
enum class HubSource { MODELSCOPE, HF_MIRROR }

/** Ordering offered by the search UI. */
enum class HubSort { DOWNLOADS, LIKES, UPDATED, NAME }

/** One repository on a hub. Not a file: repos hold several quants of the same model. */
data class HubRepo(
    val source: HubSource,
    /** `owner/repo` as the hub spells it. */
    val id: String,
    val downloads: Long,
    val likes: Long,
    /** Trimmed to a date, empty when the hub does not say. */
    val updated: String,
    /** Licence and primary task, for the small print. */
    val detail: String,
    val hasGguf: Boolean,
)

/** A `.gguf` inside a repository, with everything needed to fetch it. */
data class HubFile(
    val path: String,
    val sizeBytes: Long,
    val urls: List<String>,
) {
    val fileName: String get() = path.substringAfterLast('/')
    val prettySize: String get() = humanSize(sizeBytes)
}

/**
 * Model and file search over the public hub APIs.
 *
 * Nothing here runs in the background: a request leaves the phone only when the
 * user taps Search, and it goes to the one host they picked.
 */
object Hub {

    private const val MS_SEARCH = "https://modelscope.cn/openapi/v1/models"
    private const val MS_FILES = "https://modelscope.cn/api/v1/models"
    private const val HF_API = "https://hf-mirror.com/api/models"
    private const val HF_CDN = "https://hf-mirror.com"

    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .callTimeout(60, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    /** @throws java.io.IOException when the hub cannot be reached. */
    fun search(source: HubSource, query: String, sort: HubSort, ggufOnly: Boolean): List<HubRepo> {
        val text = query.trim()
        if (text.isEmpty()) return emptyList()
        val found = when (source) {
            HubSource.MODELSCOPE -> searchModelScope(text, sort)
            HubSource.HF_MIRROR -> searchHf(text, sort)
        }
        val visible = if (ggufOnly) found.filter { it.hasGguf } else found
        return if (sort == HubSort.NAME) visible.sortedBy { it.id.lowercase() } else visible
    }

    /** The `.gguf` files inside [repo], smallest quant first. */
    fun files(repo: HubRepo): List<HubFile> = when (repo.source) {
        HubSource.MODELSCOPE -> filesModelScope(repo.id)
        HubSource.HF_MIRROR -> filesHf(repo.id)
    }.sortedBy { it.sizeBytes }

    // -- ModelScope ---------------------------------------------------------

    private fun searchModelScope(query: String, sort: HubSort): List<HubRepo> {
        val url = MS_SEARCH.toHttpUrl().newBuilder().apply {
            addQueryParameter("search", query)
            addQueryParameter("page_size", "30")
            addQueryParameter("page_number", "1")
            when (sort) {
                HubSort.DOWNLOADS -> addQueryParameter("sort", "downloads")
                HubSort.LIKES -> addQueryParameter("sort", "likes")
                HubSort.UPDATED -> addQueryParameter("sort", "last_modified")
                HubSort.NAME -> Unit  // sorted here, the hub has no name order
            }
        }.build()

        val models = JSONObject(body(url.toString())).optJSONObject("data")
            ?.optJSONArray("models") ?: return emptyList()

        return buildList {
            for (i in 0 until models.length()) {
                val o = models.optJSONObject(i) ?: continue
                val id = o.optString("id")
                if (id.isNullOrBlank() || !id.contains('/')) continue
                val tags = o.optJSONArray("tags")?.let { arr ->
                    buildList { for (j in 0 until arr.length()) add(arr.optString(j)) }
                }.orEmpty()
                add(
                    HubRepo(
                        source = HubSource.MODELSCOPE,
                        id = id,
                        downloads = o.optLong("downloads"),
                        likes = o.optLong("likes"),
                        updated = o.optString("last_modified").take(10),
                        detail = detailOf(tags),
                        hasGguf = id.contains("gguf", true) || tags.any { it.contains("gguf", true) },
                    ),
                )
            }
        }
    }

    private fun filesModelScope(id: String): List<HubFile> {
        val url = "$MS_FILES/$id/repo/files?Revision=master&Recursive=true"
        val files = JSONObject(body(url)).optJSONObject("Data")?.optJSONArray("Files")
            ?: return emptyList()
        return buildList {
            for (i in 0 until files.length()) {
                val o = files.optJSONObject(i) ?: continue
                val path = o.optString("Path")
                if (!path.endsWith(".gguf", true)) continue
                add(
                    HubFile(
                        path = path,
                        sizeBytes = o.optLong("Size"),
                        urls = listOf(
                            "$MS_FILES/$id/repo?Revision=master&FilePath=$path",
                            "$HF_CDN/$id/resolve/main/$path",
                        ),
                    ),
                )
            }
        }
    }

    // -- Hugging Face, through the mirror -----------------------------------

    private fun searchHf(query: String, sort: HubSort): List<HubRepo> {
        val url = HF_API.toHttpUrl().newBuilder().apply {
            addQueryParameter("search", query)
            addQueryParameter("filter", "gguf")
            addQueryParameter("limit", "30")
            when (sort) {
                HubSort.DOWNLOADS, HubSort.NAME -> addQueryParameter("sort", "downloads")
                HubSort.LIKES -> addQueryParameter("sort", "likes")
                HubSort.UPDATED -> addQueryParameter("sort", "lastModified")
            }
            addQueryParameter("direction", "-1")
        }.build()

        val rows = org.json.JSONArray(body(url.toString()))
        return buildList {
            for (i in 0 until rows.length()) {
                val o = rows.optJSONObject(i) ?: continue
                val id = o.optString("id")
                if (id.isNullOrBlank() || !id.contains('/')) continue
                add(
                    HubRepo(
                        source = HubSource.HF_MIRROR,
                        id = id,
                        downloads = o.optLong("downloads"),
                        likes = o.optLong("likes"),
                        updated = (o.optString("lastModified").ifBlank { o.optString("createdAt") })
                            .take(10),
                        detail = o.optString("pipeline_tag").ifBlank { licenseOf(o) },
                        hasGguf = true,  // the query already asked for the gguf tag
                    ),
                )
            }
        }
    }

    private fun filesHf(id: String): List<HubFile> {
        val rows = org.json.JSONArray("$HF_API/$id/tree/main".let { body(it) })
        return buildList {
            for (i in 0 until rows.length()) {
                val o = rows.optJSONObject(i) ?: continue
                val path = o.optString("path")
                if (!path.endsWith(".gguf", true)) continue
                if (o.optString("type") == "directory") continue
                add(
                    HubFile(
                        path = path,
                        sizeBytes = o.optLong("size"),
                        urls = listOf(
                            "$HF_CDN/$id/resolve/main/$path",
                            "$MS_FILES/$id/repo?Revision=master&FilePath=$path",
                        ),
                    ),
                )
            }
        }
    }

    // -- plumbing -----------------------------------------------------------

    private fun body(url: String): String {
        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .header("User-Agent", "CycleUser")
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw java.io.IOException("HTTP ${response.code} from ${url.substringBefore("//").substringAfter(":")}")
            }
            return response.body?.string() ?: throw java.io.IOException("empty response")
        }
    }

    private fun detailOf(tags: List<String>): String {
        val licence = tags.firstOrNull { it.startsWith("license:") }
            ?.removePrefix("license:") ?: ""
        val task = tags.firstOrNull { it.startsWith("task:") }?.removePrefix("task:") ?: ""
        return listOf(licence, task).filter { it.isNotBlank() }.joinToString(" · ")
    }

    private fun licenseOf(repo: JSONObject): String {
        val tags = repo.optJSONArray("tags") ?: return ""
        for (i in 0 until tags.length()) {
            val tag = tags.optString(i)
            if (tag.startsWith("license:")) return tag.removePrefix("license:")
        }
        return ""
    }
}
