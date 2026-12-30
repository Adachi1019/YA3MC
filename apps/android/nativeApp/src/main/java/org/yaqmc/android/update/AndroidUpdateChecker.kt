package org.yaqmc.android.update

import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import org.json.JSONArray
import org.yaqmc.android.BuildConfig

internal data class YaqmcVersion(
    val major: Int,
    val minor: Int,
    val patch: Int,
    val channel: String?,
    val serial: Int,
) : Comparable<YaqmcVersion> {
    override fun compareTo(other: YaqmcVersion): Int =
        compareValuesBy(this, other, YaqmcVersion::major, YaqmcVersion::minor, YaqmcVersion::patch)
            .takeIf { it != 0 }
            ?: compareValues(stageRank(channel), stageRank(other.channel)).takeIf { it != 0 }
            ?: compareValues(serial, other.serial)

    val prerelease: Boolean get() = channel != null

    companion object {
        private val PATTERN = Regex(
            "^v?(0|[1-9]\\d*)\\.(0|[1-9]\\d*)\\.(0|[1-9]\\d*)(?:-(alpha|beta|rc)\\.(0|[1-9]\\d*))?$",
        )

        fun parse(raw: String): YaqmcVersion? {
            val value = raw
                .removeSuffix("-native-perf")
                .removeSuffix("-native-debug")
                .removeSuffix("-native-benchmark")
                .removeSuffix("-debug")
            val match = PATTERN.matchEntire(value) ?: return null
            return runCatching {
                YaqmcVersion(
                    match.groupValues[1].toInt(),
                    match.groupValues[2].toInt(),
                    match.groupValues[3].toInt(),
                    match.groupValues[4].ifBlank { null },
                    match.groupValues[5].ifBlank { "0" }.toInt(),
                )
            }.getOrNull()
        }

        private fun stageRank(channel: String?): Int = when (channel) {
            "alpha" -> 1
            "beta" -> 2
            "rc" -> 3
            null -> 9
            else -> 0
        }
    }
}

internal data class ReleaseCandidate(
    val version: YaqmcVersion,
    val versionName: String,
    val prerelease: Boolean,
    val releaseUrl: String,
    val notes: String,
)

internal sealed interface AndroidUpdateResult {
    data class Available(val release: ReleaseCandidate) : AndroidUpdateResult
    data object NotAvailable : AndroidUpdateResult
    data class Error(val message: String) : AndroidUpdateResult
}

internal fun selectUpdate(
    current: YaqmcVersion,
    candidates: List<ReleaseCandidate>,
): ReleaseCandidate? = candidates
    .asSequence()
    .filter { candidate ->
        candidate.version > current &&
            candidate.prerelease == candidate.version.prerelease &&
            if (current.prerelease) {
                !candidate.prerelease || candidate.version.channel == current.channel
            } else {
                !candidate.prerelease && !candidate.version.prerelease
            }
    }
    .maxByOrNull(ReleaseCandidate::version)

internal class AndroidUpdateChecker(
    private val currentVersion: String,
    private val repoSlug: String = BuildConfig.YA3MC_REPO_SLUG,
) {
    private val releasesApi: String
        get() = "https://api.github.com/repos/$repoSlug/releases?per_page=30&page=1"
    private val latestReleaseUrl: String
        get() = "https://github.com/$repoSlug/releases/latest"

    fun check(): AndroidUpdateResult {
        val current = YaqmcVersion.parse(currentVersion)
            ?: return AndroidUpdateResult.Error("The installed version is not valid SemVer")
        val apiResult = runCatching { fetchReleases() }
        if (apiResult.isSuccess) {
            return selectUpdate(current, apiResult.getOrThrow())
                ?.let(AndroidUpdateResult::Available)
                ?: AndroidUpdateResult.NotAvailable
        }
        // Fallback: follow GitHub's zero-rate-limit /releases/latest redirect (also handles
        // future username/repository renames automatically without shipping a new APK).
        val fallback = runCatching { fetchLatestReleaseRedirect() }
        if (fallback.isSuccess) {
            val candidate = fallback.getOrNull()
            return if (candidate != null) {
                selectUpdate(current, listOf(candidate))
                    ?.let(AndroidUpdateResult::Available)
                    ?: AndroidUpdateResult.NotAvailable
            } else {
                AndroidUpdateResult.NotAvailable
            }
        }
        return AndroidUpdateResult.Error("GitHub Releases could not be reached")
    }

    private fun fetchReleases(): List<ReleaseCandidate> {
        val connection = URL(releasesApi).openConnection() as HttpURLConnection
        return try {
            connection.requestMethod = "GET"
            connection.connectTimeout = 10_000
            connection.readTimeout = 10_000
            connection.instanceFollowRedirects = false
            connection.setRequestProperty("Accept", "application/vnd.github+json")
            connection.setRequestProperty("X-GitHub-Api-Version", "2026-03-10")
            connection.setRequestProperty("User-Agent", "YA3MC-Android/$currentVersion")
            check(connection.responseCode == HttpURLConnection.HTTP_OK) {
                "GitHub Releases returned HTTP ${connection.responseCode}"
            }
            val body = connection.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                val text = reader.readText()
                require(text.length <= MAX_RESPONSE_CHARS) { "GitHub Releases response is too large" }
                text
            }
            parseReleases(JSONArray(body))
        } finally {
            connection.disconnect()
        }
    }

    private fun parseReleases(array: JSONArray): List<ReleaseCandidate> = buildList {
        for (index in 0 until array.length()) {
            val release = array.optJSONObject(index) ?: continue
            if (release.optBoolean("draft")) continue
            val tag = release.optString("tag_name")
            val version = YaqmcVersion.parse(tag) ?: continue
            val prerelease = release.optBoolean("prerelease")
            val releaseUrl = release.optString("html_url").takeIf { isProjectReleaseUrl(it, repoSlug) } ?: continue
            add(
                ReleaseCandidate(
                    version = version,
                    versionName = tag.removePrefix("v"),
                    prerelease = prerelease,
                    releaseUrl = releaseUrl,
                    notes = release.optString("body").take(MAX_NOTES_CHARS),
                ),
            )
        }
    }

    private fun fetchLatestReleaseRedirect(): ReleaseCandidate? {
        var url = latestReleaseUrl
        var trustedSlug = repoSlug
        repeat(3) {
            val connection = URL(url).openConnection() as HttpURLConnection
            try {
                connection.requestMethod = "HEAD"
                connection.connectTimeout = 10_000
                connection.readTimeout = 10_000
                connection.instanceFollowRedirects = false
                connection.setRequestProperty("User-Agent", "YA3MC-Android/$currentVersion")
                val code = connection.responseCode
                val location = connection.getHeaderField("Location").orEmpty()
                if (code in setOf(301, 302, 303, 307, 308) && location.isNotBlank()) {
                    val nextUri = runCatching { URI(location) }.getOrNull() ?: return null
                    if (nextUri.scheme != "https" || !nextUri.host.equals("github.com", ignoreCase = true) ||
                        nextUri.port != -1 || nextUri.userInfo != null
                    ) {
                        return null
                    }
                    // If GitHub itself issued a permanent rename redirect for /releases/latest,
                    // follow that exact new owner/repo slug for the subsequent /releases/tag/ hop.
                    if (nextUri.path.endsWith("/releases/latest")) {
                        extractSlugFromReleasesPath(nextUri.path)?.let { trustedSlug = it }
                        url = location
                    } else if (nextUri.path.contains("/releases/tag/")) {
                        if (!isProjectReleaseUrl(location, trustedSlug)) return null
                        val tag = nextUri.path.substringAfter("/releases/tag/").substringBefore('?').substringBefore('#')
                        val version = YaqmcVersion.parse(tag) ?: return null
                        return ReleaseCandidate(
                            version = version,
                            versionName = tag.removePrefix("v"),
                            prerelease = version.prerelease,
                            releaseUrl = location,
                            notes = "",
                        )
                    } else {
                        return null
                    }
                } else {
                    return null
                }
            } finally {
                connection.disconnect()
            }
        }
        return null
    }

    companion object {
        private const val MAX_RESPONSE_CHARS = 2 * 1024 * 1024
        private const val MAX_NOTES_CHARS = 4_000

        internal fun extractSlugFromReleasesPath(path: String): String? {
            val match = Regex("^/([A-Za-z0-9._-]+/[A-Za-z0-9._-]+)/releases/(?:latest|tag/.*)$")
                .matchEntire(path)
            return match?.groupValues?.get(1)
        }

        internal fun isProjectReleaseUrl(value: String, slug: String = BuildConfig.YA3MC_REPO_SLUG): Boolean = runCatching {
            val uri = URI(value)
            uri.scheme == "https" &&
                uri.host.equals("github.com", ignoreCase = true) &&
                uri.port == -1 &&
                uri.userInfo == null &&
                uri.path.startsWith("/$slug/releases/")
        }.getOrDefault(false)
    }
}
