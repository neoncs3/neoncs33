#!/usr/bin/env python3
"""Apply Neon live-TV automatic source failover to a CloudStream source checkout."""
from pathlib import Path
import sys

PLAYER = Path("app/src/main/java/com/lagradost/cloudstream3/ui/player/GeneratorPlayer.kt")
PREFIX = "NEONLIVEAUTO1:"

def replace_once(source: str, old: str, new: str, label: str) -> str:
    count = source.count(old)
    if count != 1:
        raise RuntimeError(f"{label}: expected one source anchor, found {count}")
    return source.replace(old, new, 1)

def main() -> int:
    if not PLAYER.exists():
        raise SystemExit(f"CloudStream player source not found: {PLAYER}")
    source = PLAYER.read_text(encoding="utf-8")
    if PREFIX in source and "tryNextNeonAutoFallback" in source:
        print("Neon live failover patch already present.")
        return 0

    if "import android.net.Uri\n" not in source:
        source = replace_once(
            source,
            "import android.content.Intent\n",
            "import android.content.Intent\nimport android.net.Uri\n",
            "Uri import",
        )

    fields_anchor = "    private var currentSelectedLink: Pair<ExtractorLink?, ExtractorUri?>? = null\n"
    fields_insert = fields_anchor + r'''
    // Neon failover metadata is carried only by live-TV links from Neon providers.
    private data class NeonAutoFallbackCandidate(val url: String, val referer: String)
    private val neonAutoFallbackPrefix = "NEONLIVEAUTO1:"
    private var neonAutoFallbackBaseLink: ExtractorLink? = null
    private var neonAutoFallbackCandidates: List<NeonAutoFallbackCandidate> = emptyList()
    private var neonAutoFallbackIndex = 0

'''
    source = replace_once(source, fields_anchor, fields_insert, "failover state")

    helper_anchor = "    private fun setSubtitles(subtitle: SubtitleData?, userInitiated: Boolean): Boolean {\n"
    helper_insert = r'''    private fun resetNeonAutoFallback(link: ExtractorLink?) {
        val payload = link?.extractorData
        if (payload?.startsWith(neonAutoFallbackPrefix) != true) {
            neonAutoFallbackBaseLink = null
            neonAutoFallbackCandidates = emptyList()
            neonAutoFallbackIndex = 0
            return
        }

        neonAutoFallbackBaseLink = link
        neonAutoFallbackIndex = 0
        neonAutoFallbackCandidates = payload
            .removePrefix(neonAutoFallbackPrefix)
            .lineSequence()
            .mapNotNull { line ->
                val separator = line.indexOf('|')
                if (separator <= 0) return@mapNotNull null
                val url = runCatching { Uri.decode(line.substring(0, separator)) }.getOrNull()
                    ?: return@mapNotNull null
                val referer = runCatching { Uri.decode(line.substring(separator + 1)) }
                    .getOrNull().orEmpty()
                if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) {
                    return@mapNotNull null
                }
                NeonAutoFallbackCandidate(url, referer)
            }
            .distinctBy { it.url }
            .toList()
    }

    private fun stripNeonAutoFallbackPayload(link: ExtractorLink): ExtractorLink {
        if (link.extractorData?.startsWith(neonAutoFallbackPrefix) != true) return link
        return ExtractorLink(
            source = link.source,
            name = link.name,
            url = link.url,
            referer = link.referer,
            quality = link.quality,
            headers = link.headers,
            extractorData = null,
            type = link.type,
            audioTracks = link.audioTracks,
        )
    }

    private fun tryNextNeonAutoFallback(): Boolean {
        val base = neonAutoFallbackBaseLink ?: return false
        val candidate = neonAutoFallbackCandidates.getOrNull(neonAutoFallbackIndex) ?: return false
        neonAutoFallbackIndex += 1

        val headers = base.headers.filterKeys { !it.equals("Referer", ignoreCase = true) }.toMutableMap()
        if (candidate.referer.isNotBlank()) {
            headers["Referer"] = candidate.referer
        }
        val cleanUrl = candidate.url.substringBefore("?").substringBefore("#")
        val isHls = cleanUrl.endsWith(".m3u8", true) ||
            candidate.url.substringAfter("?", "").contains(".m3u8", true)
        val nextLink = ExtractorLink(
            source = base.source,
            name = base.name,
            url = candidate.url,
            referer = candidate.referer,
            quality = base.quality,
            headers = headers,
            extractorData = null,
            type = if (isHls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO,
            audioTracks = base.audioTracks,
        )

        showToast(
            "Yayın açılamadı. Otomatik kaynak deneniyor (" + (neonAutoFallbackIndex + 1) + "/" + (neonAutoFallbackCandidates.size + 1) + ")",
            Toast.LENGTH_SHORT
        )
        loadLink(Pair(nextLink, null), true)
        return true
    }

'''
    source = replace_once(source, helper_anchor, helper_insert + helper_anchor, "failover helpers")

    load_anchor = '''    private fun loadLink(link: VideoLink?, sameEpisode: Boolean) {
        if (link == null) return
        isPlayerActive.set(true)
'''
    load_replacement = '''    private fun loadLink(link: VideoLink?, sameEpisode: Boolean) {
        if (link == null) return
        val rawExtractorLink = link.first
        if (rawExtractorLink?.extractorData?.startsWith(neonAutoFallbackPrefix) == true) {
            resetNeonAutoFallback(rawExtractorLink)
        } else if (!sameEpisode) {
            resetNeonAutoFallback(null)
        }
        val playableLink = Pair(rawExtractorLink?.let(::stripNeonAutoFallbackPayload), link.second)
        isPlayerActive.set(true)
'''
    source = replace_once(source, load_anchor, load_replacement, "loadLink setup")

    source = replace_once(
        source,
        "            link.first?.type == ExtractorLinkType.MAGNET || link.first?.type == ExtractorLinkType.TORRENT\n",
        "            playableLink.first?.type == ExtractorLinkType.MAGNET || playableLink.first?.type == ExtractorLinkType.TORRENT\n",
        "torrent link check",
    )
    source = replace_once(source, "        currentSelectedLink = link\n", "        currentSelectedLink = playableLink\n", "selected link")
    source = replace_once(source, "        loadExtractorJob(link.first)\n", "        loadExtractorJob(playableLink.first)\n", "extractor verifier")
    source = replace_once(source, "            val (url, uri) = link\n", "            val (url, uri) = playableLink\n", "player link tuple")

    error_anchor = '''        if (!hasNextMirror()) {
            viewModel.forceClearCache = true
        }
        super.playerError(exception)
'''
    error_replacement = '''        if (tryNextNeonAutoFallback()) {
            return
        }

        if (!hasNextMirror()) {
            viewModel.forceClearCache = true
        }
        super.playerError(exception)
'''
    source = replace_once(source, error_anchor, error_replacement, "player error failover")

    PLAYER.write_text(source, encoding="utf-8")
    print("Applied Neon live-TV automatic source failover patch.")
    print(f"Updated: {PLAYER}")
    return 0

if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except Exception as exc:
        print(f"PATCH FAILED: {exc}", file=sys.stderr)
        raise SystemExit(1)
