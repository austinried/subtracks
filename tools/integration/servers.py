import hashlib
import os
import shutil
import sqlite3
import tempfile
import time
from pathlib import Path

from .subsonic import has_tracks, named_id, song_id, sub_get
from .util import get_json, http_get, poll, post_json, run, start, stop

NAV_PORT = 4533
GONIC_PORT = 4747
LMS_PORT = 5082
NC_PORT = 8090
PRUNE_PORT = 4534
LMS_KEY = "subtracks-lms"
NC_KEY = "subtracks-nextcloud"
LIB = Path(".integration/music")
PORTS = [NAV_PORT, GONIC_PORT, LMS_PORT, NC_PORT, PRUNE_PORT]

MUSIC = [
    ("7GZYpfn8wypaTR00LWeNI4", "Ugress - Retroconnaissance", 4),
    ("5gMe1SlZZzuOMkRVWJaodV", "Ugress - Kosmonaut", 4),
    ("0JnRLI5lo4eNU1pOePqfcG", "Brad Sucks - I Don't Know What I'm Doing", 12),
]

MUSIC_DOWNLOAD = "https://demo.navidrome.org/rest/download.view?u=demo&p=demo&v=1.16.1&c=subtracks-test&id="

MUSIC_ART = "https://demo.navidrome.org/rest/getCoverArt.view?u=demo&p=demo&v=1.16.1&c=subtracks-test&id="

LMS_USER_SQL = "INSERT INTO user (version,type,login_name,bcrypt_round_count,password_salt,password_hash,subsonic_enable_transcoding_by_default,subsonic_default_transcode_format,subsonic_default_transcode_bitrate,subsonic_artist_list_mode,ui_theme,ui_artist_release_sort_method,ui_enable_inline_artist_relationships,ui_inline_artist_relationships,feedback_backend,scrobbling_backend,listenbrainz_token,lastfm_api_key,lastfm_api_secret,lastfm_session_key) VALUES (1,1,'admin',7,'salt','$2y$07$R6aUyqKU1HM4uX6dtpnh0OIsgqa5JID8qaH4syPlFokL3WoATtYim',0,2,128000,0,1,7,0,0,0,0,'','','','')"


def test_servers():
    """Keep in step with TestServers.kt."""
    return [
        {"name": "navidrome", "base": f"http://localhost:{NAV_PORT}/", "user": "admin", "pass": "password"},
        {"name": "gonic", "base": f"http://localhost:{GONIC_PORT}/", "user": "admin", "pass": "admin"},
        {"name": "lms", "base": f"http://localhost:{LMS_PORT}/", "user": "admin", "pass": LMS_KEY},
        {"name": "nextcloud", "base": f"http://localhost:{NC_PORT}/index.php/apps/music/subsonic/", "user": "admin", "pass": NC_KEY},
    ]


def song_count(directory):
    if not directory.is_dir():
        return 0
    return sum(1 for f in directory.iterdir() if f.is_file() and f.suffix.lower() == ".mp3")


def ensure_music():
    if all(song_count(LIB / id) == songs and (LIB / id / "folder.jpg").exists() for id, _, songs in MUSIC):
        print(f"using test music in {LIB}")
        return
    print("downloading test music from demo.navidrome.org (one-time)")
    LIB.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory() as tmp:
        for id, name, _ in MUSIC:
            print(f"{name}...")
            archive = Path(tmp) / f"{id}.zip"
            run("curl", "-fsS", "-o", archive, MUSIC_DOWNLOAD + id)
            run("unzip", "-j", "-q", "-o", archive, "-d", LIB / id)
            run("curl", "-fsS", "-o", LIB / id / "folder.jpg", MUSIC_ART + id)


def ping(port, timeout):
    http_get(f"http://127.0.0.1:{port}/rest/ping.view?u=x&p=x&v=1.16.1&c=test", timeout)
    return True


def create_navidrome_admin(port):
    post_json(f"http://127.0.0.1:{port}/auth/createAdmin", {"username": "admin", "password": "password"})


def start_navidrome(work, address="127.0.0.1", port=NAV_PORT):
    data = work / "navidrome"
    data.mkdir()

    def ready():
        poll("navidrome", lambda: ping(port, 5))
        create_navidrome_admin(port)

    args = ["navidrome", "--address", address, "--port", str(port), "--musicfolder", LIB, "--datafolder", data, "--loglevel", "warn"]
    return start("navidrome", args, work / "navidrome.log", ready)


def start_gonic(work):
    for name in ["gonic-cache", "gonic-playlists", "gonic-podcasts"]:
        (work / name).mkdir()
    args = [
        "gonic",
        "-music-path", LIB,
        "-listen-addr", f"127.0.0.1:{GONIC_PORT}",
        "-db-path", work / "gonic.db",
        "-cache-path", work / "gonic-cache",
        "-playlists-path", work / "gonic-playlists",
        "-podcast-path", work / "gonic-podcasts",
        "-scan-at-start-enabled",
        "-http-log=false",
    ]
    return start("gonic", args, work / "gonic.log", lambda: poll("gonic", lambda: ping(GONIC_PORT, 5)))


def start_lms(work):
    lms_bin = shutil.which("lms")
    lms_home = Path(lms_bin).parent.parent
    directory = work / "lms"
    (directory / "work").mkdir(parents=True)
    conf = directory / "lms.conf"
    conf.write_text(
        (lms_home / "share/lms/lms.conf").read_text()
        .replace('working-dir = "/var/lms"', f'working-dir = "{directory}/work"')
        .replace('listen-addr = "0.0.0.0"', 'listen-addr = "127.0.0.1"')
    )

    # Seed after the first start has migrated the schema, then run for real.
    stop(start("lms database", [lms_bin, conf], directory / "bootstrap.log", lambda: poll("lms database", lambda: ping(LMS_PORT, 2), attempts=60)))

    db = sqlite3.connect(directory / "work/lms.db")
    with db:
        db.execute(LMS_USER_SQL)
        db.execute("INSERT INTO media_library (version,path,name) VALUES (0,?,'Main')", (str(LIB.resolve()),))
        db.execute(
            "INSERT INTO auth_token (version,domain,value,expiry,use_count,last_used,max_use_count,user_id) VALUES (1,'subsonic',?,NULL,0,NULL,NULL,(SELECT id FROM user WHERE login_name='admin'))",
            (LMS_KEY,),
        )
    db.close()

    base = f"http://127.0.0.1:{LMS_PORT}/"

    def ready():
        poll("lms", lambda: sub_get(base, "admin", LMS_KEY, "ping"))
        sub_get(base, "admin", LMS_KEY, "startScan")
        poll("lms scan", lambda: str(sub_get(base, "admin", LMS_KEY, "getScanStatus")["scanStatus"]["scanning"]).lower() == "false" or None)

    return start("lms", [lms_bin, conf], directory / "lms.log", ready)


def start_nextcloud(work):
    directory = work / "nextcloud"
    directory.mkdir()
    run("cp", "-r", f"{os.environ['NEXTCLOUD_DIR']}/.", directory)
    run("chmod", "-R", "u+w", directory)
    (directory / "custom_apps").mkdir()
    run("cp", "-r", os.environ["NEXTCLOUD_MUSIC_APP"], directory / "custom_apps/music")
    run("chmod", "-R", "u+w", directory / "custom_apps/music")

    def occ(*args, log):
        run("php", "-d", "memory_limit=512M", directory / "occ", *args, log=directory / log)

    occ("maintenance:install", "--database", "sqlite", "--admin-user", "admin", "--admin-pass", "password", "--data-dir", directory / "data", log="install.log")
    occ("app:enable", "music", log="enable.log")
    (directory / "data/admin/files/Music").mkdir(parents=True)
    run("cp", "-r", f"{LIB.resolve()}/.", directory / "data/admin/files/Music")
    occ("files:scan", "admin", log="files-scan.log")
    occ("music:scan", "admin", log="music-scan.log")

    db = sqlite3.connect(directory / "data/owncloud.db")
    with db:
        db.execute(
            "INSERT INTO oc_music_ampache_users (user_id, hash, description) VALUES ('admin',?,'subtracks')",
            (hashlib.sha256(NC_KEY.encode()).hexdigest(),),
        )
    db.close()

    args = ["php", "-d", "memory_limit=512M", "-S", f"127.0.0.1:{NC_PORT}", "-t", directory]
    return start("nextcloud", args, directory / "php.log", lambda: poll("nextcloud", lambda: http_get(f"http://127.0.0.1:{NC_PORT}/status.php", 3)))


def start_prune(work):
    """The prune test deletes an album from this private copy and rescans, so it must not be shared."""
    directory = work / "prune"
    music = directory / "music"
    (directory / "data").mkdir(parents=True)
    music.mkdir()
    for id, _, _ in MUSIC[:2]:
        run("cp", "-r", LIB.resolve() / id, music)

    albums_url = f"http://127.0.0.1:{PRUNE_PORT}/rest/getAlbumList2.view?u=admin&p=password&v=1.16.1&c=test&f=json&type=newest&size=500"

    def ready():
        poll("prune navidrome", lambda: ping(PRUNE_PORT, 2))
        create_navidrome_admin(PRUNE_PORT)
        poll("prune library", lambda: len(get_json(albums_url, 5)["subsonic-response"]["albumList2"]["album"]) == 2 or None)

    args = ["navidrome", "--address", "127.0.0.1", "--port", str(PRUNE_PORT), "--musicfolder", music, "--datafolder", directory / "data", "--loglevel", "warn"]
    return start("prune navidrome", args, directory / "navidrome.log", ready)


def with_names(items, names):
    return items if all(any(i["name"] == name for i in items) for name in names) else None


def prepare_fixtures(server):
    """Wait for the library, then leave the star/playlist/scrobble state the Kotlin tests assert on."""
    base, user, password = server["base"], server["user"], server["pass"]

    def get(method, params=()):
        return sub_get(base, user, password, method, params)

    artists = poll("artists", lambda: with_names([a for i in get("getArtists")["artists"]["index"] for a in i["artist"]], ["Ugress", "Brad Sucks"]))
    albums = poll("albums", lambda: with_names(get("getAlbumList2", [("type", "newest")])["albumList2"]["album"], ["Kosmonaut", "Retroconnaissance", "I Don't Know What I'm Doing"]))

    ugress = named_id(artists, "Ugress")
    kosmo = named_id(albums, "Kosmonaut")
    retro = named_id(albums, "Retroconnaissance")
    dunno = named_id(albums, "I Don't Know What I'm Doing")

    poll("album songs", lambda: (
        has_tracks(base, user, password, retro, [1, 2])
        and has_tracks(base, user, password, kosmo, [2, 4])
        and has_tracks(base, user, password, dunno, [9, 10, 11])
    ) or None)

    def song(album, track):
        return song_id(base, user, password, album, track)

    get("star", [("albumId", kosmo)])
    get("star", [("artistId", ugress)])

    songs = [song(retro, 2), song(retro, 1), song(kosmo, 2), song(kosmo, 4), song(dunno, 9), song(dunno, 10), song(dunno, 11)]
    get("createPlaylist", [("name", "Playlist 1"), *(("songId", id) for id in songs)])

    get("scrobble", [("id", song(retro, 1)), ("submission", "true")])
    time.sleep(1)
    get("scrobble", [("id", song(retro, 2)), ("submission", "true")])
    time.sleep(1)
    get("scrobble", [("id", song(kosmo, 1)), ("submission", "true")])
