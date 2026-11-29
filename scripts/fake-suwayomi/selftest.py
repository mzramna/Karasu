#!/usr/bin/env python3
"""Checks the fake server against the standard data, over HTTP, the way the app would see it.

  python3 selftest.py [--url http://127.0.0.1:4600] [--user karasu] [--password standard]

Exit status 0 when every check holds. Start the server first (server.py).
"""
import argparse
import base64
import json
import sys
import urllib.error
import urllib.request

parser = argparse.ArgumentParser()
parser.add_argument("--url", default="http://127.0.0.1:4600")
parser.add_argument("--user", default="karasu")
parser.add_argument("--password", default="standard")
args = parser.parse_args()
AUTH = "Basic " + base64.b64encode(f"{args.user}:{args.password}".encode()).decode()
failures = []


def call(method, path, body=None, auth=AUTH):
    data = json.dumps(body).encode() if body is not None else None
    request = urllib.request.Request(args.url + path, data=data, method=method, headers={"Content-Type": "application/json", **({"Authorization": auth} if auth else {})})
    try:
        with urllib.request.urlopen(request) as response:
            raw = response.read()
            return response.status, (json.loads(raw) if raw and raw[:1] in b"[{" else raw.decode())
    except urllib.error.HTTPError as e:
        return e.code, e.read().decode()


def gql(query, variables=None):
    status, body = call("POST", "/api/graphql", {"query": query, "variables": variables or {}})
    assert status == 200 and "errors" not in body, (status, body)
    return body["data"]


def check(name, condition, detail=""):
    print(("ok   " if condition else "FAIL ") + name + ("" if condition else f"  {detail}"))
    if not condition:
        failures.append(name)


call("POST", "/__reset", {}, auth=None)  # always from the standard data
status, _ = call("GET", "/api/v1/karasu/health", auth=None)
check("no credentials is a 404, like the real server", status == 404, status)
status, health = call("GET", "/api/v1/karasu/health")
check("health says ok and speaks log version 3", status == 200 and health["status"] == "ok" and health["opsVersion"] == 3, health)

expected = call("GET", "/__expected", auth=None)[1]
library = gql("query KarasuLibrary($first: Int!, $offset: Int!) { mangas { nodes { id } } }", {"first": 50, "offset": 0})["mangas"]["nodes"]
check("the library has the three standard works", len(library) == 3 and len(expected["mangas"]) == 3, library)
cats = {c["id"]: c["name"] for c in gql("query KarasuCategories { categories { nodes { id } } }")["categories"]["nodes"]}
check("the categories are the standard ones", sorted(n for n in cats.values() if n != "Default") == expected["categories"], cats)

lookup = call("GET", "/api/v1/karasu/manga/lookup?sourceId=100100100&url=/std/alpha")[1]
check("manga lookup finds Alpha with its three chapters", lookup["mangaId"] == 11 and len(lookup["chapters"]) == 3, lookup)

# what the app sends changes the state, and /__state shows it
created = gql("mutation KarasuCreateCategory($name: String!) { createCategory(input: {name: $name}) { category { id } } }", {"name": "Self-Test"})
new_id = created["createCategory"]["category"]["id"]
gql("mutation KarasuUpdateMangaCategories($id: Int!, $add: [Int!], $remove: [Int!]) { updateMangaCategories(input: {id: $id}) { clientMutationId } }", {"id": 13, "add": [new_id], "remove": []})
gql("mutation KarasuUpdateChapters($id0: Int!, $patch0: UpdateChapterPatchInput!) { c0: updateChapter(input: {id: $id0}) { clientMutationId } }", {"id0": 112, "patch0": {"isRead": True, "lastPageRead": 2}})
state = call("GET", "/__state", auth=None)[1]
gamma = next(m for m in state["mangas"] if m["url"] == "/std/gamma")
alpha = next(m for m in state["mangas"] if m["url"] == "/std/alpha")
check("a created category and a link are held", "Self-Test" in gamma["categories"] and any(c["name"] == "Self-Test" for c in state["categories"]), gamma)
check("a chapter marked read is held", next(c for c in alpha["chapters"] if c["url"] == "/std/alpha/c2")["isRead"] is True, alpha)

status, body = call("POST", "/api/graphql", {"query": "query KarasuNope { x }"})
check("an operation it does not know is an error, not silence", status == 200 and "errors" in body, body)

call("POST", "/__reset", {}, auth=None)  # and leave it as it was found
print(f"\n{len(failures)} failed" if failures else "\nall checks passed")
sys.exit(1 if failures else 0)
