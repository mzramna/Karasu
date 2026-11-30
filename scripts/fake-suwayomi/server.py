#!/usr/bin/env python3
"""A stand-in for the Suwayomi-Server fork, with fixed data, for testing the Karasu app without the real server.

It speaks only what the app uses to sync: the GraphQL operations the app sends (named KarasuXxx) and the REST routes under
/api/v1/karasu/. The data comes from dataset.json and never changes between runs, so a test can say exactly what must arrive.

Beyond the app's API it has three routes for tests, with no authentication:
  GET /__state     what the server holds now, and what the app has sent it
  GET /__expected  what the app must hold after its first sync, derived from the dataset
  GET /__health    "ok", for waiting until the server is up
  POST /__reset    back to the standard data, as if the server had just been started

  python3 server.py [--port 4600] [--bind 0.0.0.0] [--user karasu] [--password standard]
Only the Python standard library is needed.
"""
import argparse
import base64
import copy
import json
import re
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, urlparse

HERE = Path(__file__).resolve().parent


class State:
    """Everything the server holds. One lock: the app's requests are few and the test must see a consistent state."""

    def __init__(self, dataset):
        self.lock = threading.RLock()
        self.dataset = dataset
        self.source_id = dataset["sourceId"]
        self.categories = [dict(c) for c in dataset["categories"]]
        self.next_category = max(c["id"] for c in self.categories) + 1
        self.mangas = []
        for m in dataset["mangas"]:
            self.mangas.append({
                "id": m["id"], "url": m["url"], "title": m["title"], "author": m.get("author"), "status": m.get("status", "UNKNOWN"),
                "inLibrary": True, "categoryIds": list(m.get("categories", [])),
                "chapters": [
                    {"id": c["id"], "url": c["url"], "name": c["name"], "number": float(c["number"]), "isRead": c["read"],
                     "lastPageRead": c["page"], "lastReadAt": 1_700_000_000 if c["read"] else 0}
                    for c in m["chapters"]
                ],
            })
        self.stores = []
        self.installed = set()
        self.policy = "SERVER_ONLY"
        self.operations = []       # what the app has published, in order
        self.deletions = []
        self.requests = []         # "METHOD path" of every authenticated request, for the test to look at
        self.devices = set()

    def reset(self):
        """Back to the standard data, as if the server had just been started."""
        lock = self.lock
        self.__dict__.update(State(self.dataset).__dict__)
        self.lock = lock

    def manga(self, ref):
        return next((m for m in self.mangas if m["id"] == ref), None)

    def category(self, ref):
        return next((c for c in self.categories if c["id"] == ref), None)

    def snapshot(self):
        names = {c["id"]: c["name"] for c in self.categories}
        return {
            "categories": [{"id": c["id"], "name": c["name"]} for c in self.categories],
            "mangas": [
                {
                    "url": m["url"], "title": m["title"], "inLibrary": m["inLibrary"],
                    "categories": sorted(names[i] for i in m["categoryIds"] if i in names),
                    "chapters": [{"url": c["url"], "isRead": c["isRead"], "lastPageRead": c["lastPageRead"]} for c in m["chapters"]],
                }
                for m in self.mangas
            ],
            "extensionStores": list(self.stores),
            "installedExtensions": sorted(self.installed),
            "downloadPolicy": self.policy,
            "operations": copy.deepcopy(self.operations),
            "requests": list(self.requests),
            "devices": sorted(self.devices),
        }

    def expected_on_app(self):
        """What the app holds after its first sync: the works, their chapters' read state, and their categories, by name."""
        names = {c["id"]: c["name"] for c in self.dataset["categories"]}
        return {
            "sourceId": self.source_id,
            "categories": sorted(c["name"] for c in self.dataset["categories"] if not c.get("default")),
            "mangas": [
                {
                    "url": m["url"], "title": m["title"],
                    "categories": sorted(names[i] for i in m.get("categories", [])),
                    "chapters": [{"url": c["url"], "name": c["name"], "isRead": c["read"]} for c in m["chapters"]],
                }
                for m in self.dataset["mangas"]
            ],
        }


def category_json(c):
    return {"id": c["id"], "name": c["name"], "order": c["id"], "default": bool(c.get("default"))}


def make_handler(state, user, password):
    expected_auth = "Basic " + base64.b64encode(f"{user}:{password}".encode()).decode()

    class Handler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def log_message(self, fmt, *args):
            sys.stderr.write("[fake-suwayomi] %s\n" % (fmt % args))

        # ---------------------------------------------------------------- plumbing
        def send(self, status, body=None, content_type="application/json"):
            payload = b"" if body is None else (body if isinstance(body, bytes) else json.dumps(body).encode())
            self.send_response(status)
            self.send_header("Content-Type", content_type)
            self.send_header("Content-Length", str(len(payload)))
            self.end_headers()
            if self.command != "HEAD" and status != 204:
                self.wfile.write(payload)

        def read_body(self):
            length = int(self.headers.get("Content-Length") or 0)
            raw = self.rfile.read(length) if length else b""
            if self.headers.get("Content-Encoding") == "gzip":
                import gzip
                raw = gzip.decompress(raw)
            return raw

        def handle_any(self):
            url = urlparse(self.path)
            path = url.path
            query = {k: v[0] for k, v in parse_qs(url.query).items()}
            if path == "/__health":
                return self.send(200, b"ok", "text/plain")
            if path == "/__state":
                with state.lock:
                    return self.send(200, state.snapshot())
            if path == "/__expected":
                return self.send(200, state.expected_on_app())
            if path == "/__reset" and self.command == "POST":
                self.read_body()
                with state.lock:
                    state.reset()
                return self.send(200, {"reset": True})
            if self.headers.get("Authorization") != expected_auth:
                # like the real server: no credentials, or wrong ones, is a plain 404
                return self.send(404, b"Not Found", "text/plain")
            body = self.read_body() if self.command in ("POST", "PUT") else b""
            device = self.headers.get("X-Karasu-Device", "")
            with state.lock:
                state.requests.append(f"{self.command} {path}")
                if device:
                    state.devices.add(device)
                try:
                    if path == "/api/graphql":
                        return self.send(200, graphql(state, json.loads(body or b"{}")))
                    if path.startswith("/api/v1/karasu/"):
                        return rest(self, state, self.command, path[len("/api/v1/karasu/"):], query, body, device)
                except Exception as e:  # a test fixture must say what went wrong, not hang the app
                    sys.stderr.write(f"[fake-suwayomi] error: {e!r}\n")
                    return self.send(500, {"error": repr(e)})
            return self.send(404, {"error": "no such route"})

        do_GET = do_POST = do_PUT = do_DELETE = do_HEAD = handle_any

    return Handler


# -------------------------------------------------------------------------------- REST
def rest(h, state, method, route, query, body, device):
    if route == "health" and method == "GET":
        return h.send(200, {
            "status": "ok", "serverVersion": "fake-standard", "apiVersion": 1, "opsVersion": 3,
            "database": {"type": "FAKE"},
            "storage": {"type": "local", "path": "/fake/downloads", "freeBytes": 1_000_000_000, "totalBytes": 2_000_000_000},
        })
    if route == "policy" and method == "GET":
        return h.send(200, {"downloadPolicy": state.policy})
    if route == "policy" and method == "PUT":
        state.policy = json.loads(body)["downloadPolicy"]
        return h.send(200, {"downloadPolicy": state.policy})
    if route == "merged" and method == "GET":
        return h.send(200, [])
    if route == "merged" and method == "PUT":
        return h.send(404, {"error": "the fake server keeps no merged sources"})
    if route == "history" and method == "PUT":
        # {"entries": [{"chapterId", "lastReadAt"}]}: seconds since the epoch, 0 takes the chapter out of the history
        updated = 0
        for entry in json.loads(body).get("entries", []):
            for m in state.mangas:
                for c in m["chapters"]:
                    if c["id"] == entry["chapterId"]:
                        c["lastReadAt"] = entry["lastReadAt"]
                        updated += 1
        return h.send(200, {"updated": updated})
    if route == "deletions" and method == "GET":
        after = int(query.get("afterId", 0))
        return h.send(200, [d for d in state.deletions if d["id"] > after])
    if route == "deletions" and method == "POST":
        return h.send(200, {"queued": 0})
    if route == "manga/lookup" and method == "GET":
        m = next((m for m in state.mangas if state.source_id == query.get("sourceId") and m["url"] == query.get("url")), None)
        if not m:
            return h.send(404, {"error": "Manga not found"})
        return h.send(200, {
            "mangaId": m["id"], "title": m["title"],
            "chapters": [{"chapterId": c["id"], "url": c["url"], "chapterNumber": c["number"], "downloaded": False, "sizeBytes": -1} for c in m["chapters"]],
        })
    if route == "chapter/lookup" and method == "GET":
        for m in state.mangas:
            if state.source_id == query.get("sourceId") and m["url"] == query.get("mangaUrl", query.get("url")):
                c = next((c for c in m["chapters"] if c["url"] == query.get("chapterUrl")), None)
                if c:
                    return h.send(200, {"chapterId": c["id"], "mangaId": m["id"], "downloaded": False, "sizeBytes": 0})
        return h.send(404, {"error": "Chapter not found"})
    if route == "operations" and method == "GET":
        return h.send(200, {"operations": [], "lastSeq": len(state.operations), "serverTime": int(time.time() * 1000), "minSeq": 1, "resetRequired": False})
    if route == "operations" and method == "POST":
        ops = json.loads(body).get("operations", [])
        known = {o["id"] for o in state.operations}
        accepted = [o for o in ops if o["id"] not in known]
        state.operations.extend(accepted)
        return h.send(200, {"accepted": len(accepted), "duplicates": len(ops) - len(accepted)})
    return h.send(404, {"error": f"the fake server has no route {method} {route}"})


# -------------------------------------------------------------------------------- GraphQL
def graphql(state, request):
    query = request.get("query", "")
    variables = request.get("variables") or {}
    name = (re.search(r"\b(?:query|mutation)\s+(Karasu\w+)", query) or [None, None])[1]
    if name is None and "deleteCategory" in query:
        name = "DeleteCategory"
    handler = GRAPHQL.get(name)
    if handler is None:
        return {"errors": [{"message": f"the fake server does not know the operation {name!r}"}]}
    return {"data": handler(state, variables, query)}


def g_library(state, v, q):
    first, offset = v["first"], v["offset"]
    visible = [m for m in state.mangas if m["inLibrary"]]
    page = visible[offset:offset + first]
    return {"mangas": {
        "nodes": [{
            "id": m["id"], "sourceId": state.source_id, "url": m["url"], "title": m["title"], "thumbnailUrl": None,
            "author": m["author"], "artist": None, "description": None, "genre": [], "status": m["status"],
            "categories": {"nodes": [{"id": i} for i in m["categoryIds"]]},
            "chapters": {"nodes": [
                {"id": c["id"], "url": c["url"], "name": c["name"], "chapterNumber": c["number"], "scanlator": None, "uploadDate": 0,
                 "sourceOrder": idx, "isRead": c["isRead"], "lastPageRead": c["lastPageRead"], "lastReadAt": c["lastReadAt"]}
                for idx, c in enumerate(m["chapters"])
            ]},
        } for m in page],
        "pageInfo": {"hasNextPage": offset + first < len(visible)},
    }}


def g_categories(state, v, q):
    return {"categories": {"nodes": [category_json(c) for c in state.categories]}}


def g_create_category(state, v, q):
    c = {"id": state.next_category, "name": v["name"]}
    state.next_category += 1
    state.categories.append(c)
    return {"createCategory": {"category": category_json(c)}}


def g_rename_category(state, v, q):
    c = state.category(v["id"])
    c["name"] = v["name"]
    return {"updateCategory": {"category": category_json(c)}}


def g_update_manga_categories(state, v, q):
    m = state.manga(v["id"])
    for i in v.get("add") or []:
        if i not in m["categoryIds"]:
            m["categoryIds"].append(i)
    for i in v.get("remove") or []:
        if i in m["categoryIds"]:
            m["categoryIds"].remove(i)
    return {"updateMangaCategories": {"clientMutationId": None}}


def g_update_chapters(state, v, q):
    out, n = {}, 0
    while f"id{n}" in v:
        chapter = next((c for m in state.mangas for c in m["chapters"] if c["id"] == v[f"id{n}"]), None)
        patch = v[f"patch{n}"]
        if chapter is not None:
            if patch.get("isRead") is not None:
                chapter["isRead"] = patch["isRead"]
            if patch.get("lastPageRead") is not None:
                chapter["lastPageRead"] = patch["lastPageRead"]
                chapter["lastReadAt"] = int(time.time())
        out[f"c{n}"] = {"clientMutationId": None}
        n += 1
    return out


def g_remove_from_library(state, v, q):
    state.manga(v["id"])["inLibrary"] = False
    return {"updateManga": {"clientMutationId": None}}


def g_extension_stores(state, v, q):
    return {"extensionStores": {"nodes": [{"indexUrl": u} for u in state.stores]}}


def g_add_store(state, v, q):
    if v["indexUrl"] not in state.stores:
        state.stores.append(v["indexUrl"])
    return {"addExtensionStore": {"extensionStore": {"indexUrl": v["indexUrl"]}}}


def g_remove_store(state, v, q):
    if v["indexUrl"] in state.stores:
        state.stores.remove(v["indexUrl"])
    return {"removeExtensionStore": {"clientMutationId": None}}


def g_installed_extensions(state, v, q):
    return {"extensions": {"nodes": [{"pkgName": p, "isInstalled": True} for p in sorted(state.installed)]}}


def g_extensions_by_pkg(state, v, q):
    return {"extensions": {"nodes": []}}  # the fake's repositories offer nothing


def g_install_extension(state, v, q):
    return {"updateExtension": {"extension": {"pkgName": v["id"]}}}


def g_delete_category(state, v, q):
    cid = int(re.search(r"categoryId:\s*(\d+)", q).group(1))
    state.categories = [c for c in state.categories if c["id"] != cid]
    for m in state.mangas:
        if cid in m["categoryIds"]:
            m["categoryIds"].remove(cid)
    return {"deleteCategory": {"category": {"id": cid}}}


GRAPHQL = {
    "KarasuLibrary": g_library,
    "KarasuCategories": g_categories,
    "KarasuCreateCategory": g_create_category,
    "KarasuRenameCategory": g_rename_category,
    "KarasuUpdateMangaCategories": g_update_manga_categories,
    "KarasuUpdateChapters": g_update_chapters,
    "KarasuRemoveFromLibrary": g_remove_from_library,
    "KarasuExtensionStores": g_extension_stores,
    "KarasuAddExtensionStore": g_add_store,
    "KarasuRemoveExtensionStore": g_remove_store,
    "KarasuInstalledExtensions": g_installed_extensions,
    "KarasuExtensionsByPkg": g_extensions_by_pkg,
    "KarasuInstallExtension": g_install_extension,
    "DeleteCategory": g_delete_category,
}


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--port", type=int, default=4600)
    parser.add_argument("--bind", default="0.0.0.0")
    parser.add_argument("--user", default="karasu")
    parser.add_argument("--password", default="standard")
    parser.add_argument("--dataset", default=str(HERE / "dataset.json"))
    args = parser.parse_args()
    state = State(json.loads(Path(args.dataset).read_text()))
    server = ThreadingHTTPServer((args.bind, args.port), make_handler(state, args.user, args.password))
    sys.stderr.write(f"[fake-suwayomi] listening on {args.bind}:{args.port} as {args.user}\n")
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
