"""Add the v16 module's generated source metadata to the legacy Inspector output."""
import json
import sys
from pathlib import Path

info = json.loads(Path(sys.argv[1]).read_text())
out = Path("output.json")
index = json.loads(out.read_text())
package = "eu.kanade.tachiyomi.animeextension.all.missavxun"
assert info["packageName"] == package and info["name"] == "MissAV Xun"
assert info["extensionLib"] == "16" and info["contentWarning"] == 3
assert package not in index
source, = info["sources"]
assert source["name"] == "MissAV" and source["lang"] == "all"
assert str(source["id"]) == "168969881246615628"
assert source["baseUrl"] == "https://missav.live"
index[package] = [dict(source, id=str(source["id"]), versionId=1)]
out.write_text(json.dumps(index, ensure_ascii=False))
