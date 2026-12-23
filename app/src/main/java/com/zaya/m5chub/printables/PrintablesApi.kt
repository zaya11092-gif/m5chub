package com.zaya.m5chub.printables

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Printables.com client. The old REST endpoints (/api/v1/...) are gone (404),
 * so everything goes through the site's GraphQL API. Search and file listing
 * work without a token; user tokens are still accepted for private content.
 */
class PrintablesApi(private val token: String) {

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    private val jsonType = "application/json".toMediaType()

    /** POST a GraphQL operation; returns `data` or throws with the server message. */
    private fun gql(operationName: String, query: String, variables: JSONObject): JSONObject {
        val payload = JSONObject()
            .put("operationName", operationName)
            .put("query", query)
            .put("variables", variables)
        val b = Request.Builder().url("https://api.printables.com/graphql/")
            .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/126.0 Safari/537.36")
            .header("Accept", "application/json")
            .post(payload.toString().toRequestBody(jsonType))
        if (token.isNotBlank()) b.header("Authorization", "Bearer $token")
        client.newCall(b.build()).execute().use { r ->
            val body = r.body?.string() ?: throw RuntimeException("empty response (${r.code})")
            if (!r.isSuccessful) throw RuntimeException("HTTP ${r.code}")
            val o = JSONObject(body)
            val errs = o.optJSONArray("errors")
            if (errs != null && errs.length() > 0) {
                throw RuntimeException(errs.getJSONObject(0).optString("message", "GraphQL error"))
            }
            return o.getJSONObject("data")
        }
    }

    // ================= search =================

    data class Model(
        val id: Int,
        val name: String,
        val likes: Int,
        val image: String,
        val downloads: Int = -1,
    )

    private val SEARCH_QUERY = """
    query SearchModels(${'$'}query: String!, ${'$'}limit: Int, ${'$'}ordering: SearchChoicesEnum) {
      result: searchPrints2(query: ${'$'}query, printType: print, limit: ${'$'}limit, ordering: ${'$'}ordering) {
        items { ...Model __typename }
      }
    }
    fragment AvatarUser on UserType { id handle publicUsername __typename }
    fragment Model on PrintType {
        id name slug ratingAvg likesCount downloadCount datePublished
        user { ...AvatarUser __typename }
        image { filePath }
        __typename
    }
    """

    /** Blank query + "popular" gives the default featured feed; else best_match. */
    fun search(query: String, cursor: String? = null): Pair<List<Model>, String?> {
        val vars = JSONObject()
            .put("query", query.trim())
            .put("limit", 30)
            .put("ordering", if (query.trim().isEmpty()) "popular" else "best_match")
        val data = gql("SearchModels", SEARCH_QUERY, vars)
        val items = data.optJSONObject("result")?.optJSONArray("items") ?: JSONArray()
        val list = mutableListOf<Model>()
        for (i in 0 until items.length()) {
            val h = items.getJSONObject(i)
            val img = h.optJSONObject("image")?.optString("filePath") ?: ""
            list.add(Model(
                id = h.optInt("id"),
                name = h.optString("name"),
                likes = h.optInt("likesCount", 0),
                image = img,
                downloads = h.optInt("downloadCount", -1),
            ))
        }
        return list to null
    }

    // ================= files =================

    data class GcodeFile(
        val id: Int,
        val name: String,
        val size: Long,
        val url: String, // filled in by download(); GraphQL gives temp links only
        val type: String, // "stl" | "3mf" | "gcode" | "other"
        val modelId: Int,
        val dlType: String, // DownloadFileTypeEnum for getDownloadLink
    )

    private val FILES_QUERY = """
    query ModelFiles(${'$'}id: ID!) {
      model: print(id: ${'$'}id) {
        id filesType
        gcodes { id name fileSize __typename }
        stls { id name fileSize __typename }
        otherFiles { id name fileSize __typename }
        __typename
      }
    }
    """

    private fun extType(name: String): String = when {
        name.endsWith(".stl", true) -> "stl"
        name.endsWith(".3mf", true) -> "3mf"
        name.endsWith(".gcode", true) || name.endsWith(".gco", true) -> "gcode"
        else -> "other"
    }

    fun files(printId: Int): List<GcodeFile> {
        val data = gql("ModelFiles", FILES_QUERY, JSONObject().put("id", printId.toString()))
        val m = data.optJSONObject("model") ?: return emptyList()
        val out = mutableListOf<GcodeFile>()
        fun addArr(arr: JSONArray?, dlType: String) {
            for (i in 0 until (arr?.length() ?: 0)) {
                val f = arr!!.getJSONObject(i)
                val name = f.optString("name")
                val t = extType(name)
                if (t == "other" && dlType == "stl") continue // non-model junk
                out.add(GcodeFile(
                    id = f.optInt("id"),
                    name = name,
                    size = f.optLong("fileSize", 0),
                    url = "",
                    type = t,
                    modelId = printId,
                    dlType = dlType,
                ))
            }
        }
        addArr(m.optJSONArray("gcodes"), "gcode")
        addArr(m.optJSONArray("stls"), "stl")
        addArr(m.optJSONArray("otherFiles"), "other")
        return out
    }

    /** Resolve a temporary direct download link, then stream the file to [dest]. */
    fun download(file: GcodeFile, dest: File): Boolean {
        val q = """
        mutation GetDownloadLink(${'$'}id: ID!, ${'$'}modelId: ID!, ${'$'}fileType: DownloadFileTypeEnum!, ${'$'}source: DownloadSourceEnum!) {
          getDownloadLink(id: ${'$'}id, printId: ${'$'}modelId, fileType: ${'$'}fileType, source: ${'$'}source) {
            ok
            errors { field messages __typename }
            output { link ttl __typename }
            __typename
          }
        }
        """
        return try {
            val data = gql("GetDownloadLink", q, JSONObject()
                .put("id", file.id.toString())
                .put("modelId", file.modelId.toString())
                .put("fileType", file.dlType)
                .put("source", "model_detail"))
            val res = data.optJSONObject("getDownloadLink")
            val link = res?.optJSONObject("output")?.optString("link") ?: ""
            if (link.isEmpty()) {
                android.util.Log.e("PrintablesApi", "getDownloadLink failed: $res")
                false
            } else downloadUrl(link, dest)
        } catch (e: Exception) {
            android.util.Log.e("PrintablesApi", "download mutation threw", e)
            false
        }
    }

    /** GET a (temp) media URL to disk — no auth header needed. */
    fun downloadUrl(url: String, dest: File): Boolean {
        return try {
            val req = Request.Builder().url(url)
                // Cloudflare 403s okhttp's default UA on files.printables.com
                .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/126.0 Safari/537.36")
                .build()
            client.newBuilder().readTimeout(0, TimeUnit.MILLISECONDS).build()
                .newCall(req).execute().use { r ->
                    android.util.Log.i("PrintablesApi", "GET $url -> ${r.code}")
                    if (!r.isSuccessful) return false
                    dest.outputStream().use { o -> r.body!!.byteStream().copyTo(o) }
                }
            dest.exists() && dest.length() > 0
        } catch (e: Exception) {
            android.util.Log.e("PrintablesApi", "downloadUrl threw", e)
            false
        }
    }

    // ================= model detail =================

    data class ModelDetail(
        val id: Int,
        val name: String,
        val author: String,
        val description: String,
        val summary: String,
        val likes: Int,
        val downloads: Int,
        val rating: Double,
        val images: List<String>,
    )

    data class Comment(val author: String, val text: String, val date: String, val replies: Int)

    private val DETAIL_QUERY = """
    query ModelDetail(${'$'}id: ID!) {
      print(id: ${'$'}id) {
        id name description summary likesCount downloadCount ratingAvg
        images { filePath }
        user { publicUsername }
        __typename
      }
    }
    """

    fun modelDetail(printId: Int): ModelDetail? {
        val data = gql("ModelDetail", DETAIL_QUERY, JSONObject().put("id", printId.toString()))
        val o = data.optJSONObject("print") ?: return null
        val imgs = mutableListOf<String>()
        o.optJSONArray("images")?.let { arr ->
            for (i in 0 until arr.length()) {
                val p = arr.optJSONObject(i)?.optString("filePath") ?: continue
                if (p.isNotEmpty()) imgs.add(imageUrl(p))
            }
        }
        return ModelDetail(
            id = o.optInt("id", printId),
            name = o.optString("name", "?"),
            author = o.optJSONObject("user")?.optString("publicUsername", "?") ?: "?",
            description = stripHtml(o.optString("description", "")),
            summary = stripHtml(o.optString("summary", "")),
            likes = o.optInt("likesCount", 0),
            downloads = o.optInt("downloadCount", 0),
            rating = o.optString("ratingAvg", "0").toDoubleOrNull() ?: 0.0,
            images = imgs,
        )
    }

    /** GraphQL comments schema not publicly documented — comments are skipped. */
    fun comments(printId: Int): List<Comment> = emptyList()

    companion object {
        fun stripHtml(html: String): String {
            var t = html
                .replace(Regex("<br\\s*/?>"), "\n")
                .replace(Regex("</(p|div|li|h[1-6])>"), "\n")
                .replace(Regex("<li>"), "• ")
                .replace(Regex("<[^>]+>"), "")
            val ents = mapOf(
                "&amp;" to "&",
                "&lt;" to "<",
                "&gt;" to ">",
                "&quot;" to "\"",
                "&#39;" to "'",
                "&apos;" to "'",
                "&nbsp;" to " ",
                "&hellip;" to "…",
            )
            for ((k, v) in ents) t = t.replace(k, v)
            return t.replace(Regex("\n{3,}"), "\n\n").trim()
        }

        fun imageUrl(path: String): String =
            if (path.startsWith("http")) path else "https://media.printables.com/$path"
    }
}
