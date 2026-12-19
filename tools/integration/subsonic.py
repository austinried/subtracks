from urllib.parse import quote

from .util import get_json


def sub_url(base, user, password, method, params):
    # Nextcloud reads repeated (array) params from the raw query string without URL-decoding, so ids
    # must keep their unreserved characters.
    query = [("u", user), ("p", password), ("v", "1.16.1"), ("c", "subtracks-test"), ("f", "json"), *params]
    return f"{base}rest/{method}.view?" + "&".join(f"{k}={quote(str(v), safe='')}" for k, v in query)


def sub_get(base, user, password, method, params=()):
    response = get_json(sub_url(base, user, password, method, params))["subsonic-response"]
    if response["status"] == "failed":
        raise RuntimeError(f"{method} failed: {response.get('error', {}).get('message', 'unknown error')}")
    return response


def named_id(entities, name):
    return next(e["id"] for e in entities if e["name"] == name)


def album_songs(base, user, password, album):
    return sub_get(base, user, password, "getAlbum", [("id", album)])["album"]["song"]


def song_id(base, user, password, album, track):
    return next(s["id"] for s in album_songs(base, user, password, album) if s.get("track") == track)


def has_tracks(base, user, password, album, tracks):
    return set(tracks) <= {s.get("track") for s in album_songs(base, user, password, album)}
