"""Prepare only the MissAV module inside a clean, pinned Yūzōnō checkout."""
from pathlib import Path
import shutil
import subprocess
import sys

PIN = '3057561f8f166e1feef3a849c0532dfd0caf8015'
root = Path(sys.argv[1]).resolve()
overlay = Path(__file__).resolve().parent
if subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=root, text=True).strip() != PIN:
    raise SystemExit('Unexpected Yūzōnō revision')
original = root / 'src/all/missav'
module = original.with_name('missavxun')
package = 'eu.kanade.tachiyomi.animeextension.all.missav'
target = module / 'src' / (package + 'xun').replace('.', '/')
target.mkdir(parents=True)
for name in ['MissAvApi.kt', 'MissAVFilters.kt']:
    text = (original / 'src' / package.replace('.', '/') / name).read_text()
    text = text.replace('package ' + package + '\n', 'package ' + package + 'xun\n')
    if name == 'MissAVFilters.kt':
        text = text.replace("options[state].second.takeUnless { state == 0 }", "options.getOrNull(state)?.second?.takeIf { it.isNotBlank() }")
        # Index zero means "unspecified". Upstream labels that slot "Release date".
        text = text.replace('Pair("Release date", "released_at"),', 'Pair("默认排序", ""),\n            Pair("发行日期", "released_at"),')
        for old, new in [
            ('Sort by', '排序'), ('Recent update', '最近更新'), ('Today views', '今日播放量'),
            ('Weekly views', '本周播放量'), ('Monthly views', '本月播放量'),
            ('Total views', '总播放量'), ('Genres', '分类'), ('<Select>', '全部分类'),
            ('Genre filters ignored with text search!!', '输入关键词时按相关度搜索，清空搜索框后可按分类和排序浏览。'),
        ]:
            text = text.replace('"' + old + '"', '"' + new + '"')
    (target / name).write_text(text)
shutil.copytree(original / 'res', module / 'res')
shutil.copytree(overlay / 'test', module / 'test')
shutil.copyfile(overlay / 'build.gradle.kts', module / 'build.gradle.kts')
for path in (overlay / 'src').glob('*.kt'):
    shutil.copyfile(path, target / path.name)

# Only this isolated module uses the modified helpers. Resolve relative HLS
# entries against the final response URL after a redirect at either level.
def replace_once(file, old, new):
    data = file.read_text()
    if data.count(old) != 1:
        raise ValueError(f'Unexpected upstream in {file.name}')
    file.write_text(data.replace(old, new))

playlist = root / 'lib/playlistutils/src/aniyomi/lib/playlistutils/PlaylistUtils.kt'
replace_once(playlist, """        val masterPlaylist = client.newCall(GET(playlistUrl, masterHeaders))
            .execute().bodyString()

        val variants = parseHlsMasterPlaylist(playlistUrl, masterPlaylist)""", """        val (resolvedUrl, masterPlaylist) = client.newCall(GET(playlistUrl, masterHeaders)).execute().use {
            if (!it.isSuccessful) throw java.io.IOException("MissAV 播放列表请求失败（HTTP ${it.code}）")
            val body = it.body.string().removePrefix("\\uFEFF").trimStart()
            if (!body.startsWith("#EXTM3U")) throw java.io.IOException("MissAV 未返回有效的播放列表")
            it.request.url.toString() to body
        }

        val variants = parseHlsMasterPlaylist(resolvedUrl, masterPlaylist)""")
server = root / 'lib/m3u8server/src/aniyomi/lib/m3u8server/M3u8HttpServer.kt'
replace_once(server, 'val m3u8Content = fetchM3u8Content(url, headers)',
             'val (effectiveUrl, m3u8Content) = fetchM3u8Content(url, headers)')
replace_once(server, 'modifyM3u8Content(m3u8Content, url, port,', 'modifyM3u8Content(m3u8Content, effectiveUrl, port,')
signature = 'fun fetchM3u8Content(url: String, headers: Map<String, String> = emptyMap()): '
replace_once(server, signature + 'String =', signature + 'Pair<String, String> =')
for spaces in (16, 20):
    indent = ' ' * spaces
    replace_once(server, '\n' + indent + 'content\n', '\n' + indent + 'response.request.url.toString() to content\n')

# Some CDNs return an HTML or JSON error with HTTP 200. Never turn those
# bodies into local media URLs or cache them as successfully downloaded TS.
replace_once(server, '        val lines = content.lines()', r'''        val lines = content.trimStart().removePrefix("\uFEFF").trimStart().lines().map { it.trim() }
        if (lines.firstOrNull() != "#EXTM3U") {
            throw UpstreamStatusException(502, originalUrl, "Invalid media playlist")
        }
        var nextIsVariant = false''')
replace_once(server, '                line.startsWith("#") || line.isBlank() -> {', '''                line.startsWith("#EXT-X-STREAM-INF:") -> {
                    nextIsVariant = true
                    modifiedLines.add(line)
                }
                line.startsWith("#") || line.isBlank() -> {''')
replace_once(server, '''                    if (resolvedUrl.contains(".m3u8", ignoreCase = true)) {
                        val encodedUrl = URLEncoder.encode(resolvedUrl, Charsets.UTF_8.name())''',
             '''                    val isPlaylist = nextIsVariant || resolvedUrl.toHttpUrlOrNull()?.encodedPath?.endsWith(".m3u8", true) == true
                    nextIsVariant = false
                    if (isPlaylist) {''')
replace_once(server, '            val stripped = stripInterleavedJunk(plaintext)', r'''            if (plaintext.isEmpty() || plaintext[0] != 0x47.toByte()) {
                val prefix = String(plaintext, 0, minOf(plaintext.size, 128), Charsets.UTF_8)
                    .removePrefix("\uFEFF").trimStart().lowercase()
                if (plaintext.isEmpty() || prefix.startsWith("<html") || prefix.startsWith("<!doctype") ||
                    prefix.startsWith("<?xml") || prefix.startsWith("<error") || prefix.startsWith("{\"")
                ) {
                    throw UpstreamStatusException(502, url, "Empty or non-media segment")
                }
            }
            val stripped = stripInterleavedJunk(plaintext)''')
