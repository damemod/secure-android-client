import json
from pathlib import Path

root = Path(__file__).resolve().parent
documents = {str(p.relative_to(root)): json.loads(p.read_text()) for p in root.rglob("*.json")}
catalog = documents["scenarios.json"]
routes = catalog["requests"]
manifest = documents["current/manifest.json"]
assert manifest["id"] == catalog["sourceId"]
assert set(manifest["site"]["endpoints"]) == {"home", "search", "detail"}
for key, route in routes.items():
    body = documents[route["body"]]
    if route["kind"] == "independentRecommendation":
        assert route["anchorId"] == catalog["works"]["A"], key
        assert route["body"].startswith("candidate/"), key
    if key.endswith("failure"):
        assert route["status"] == 503 and "error" in body, key
    elif route["kind"] != "detail":
        assert isinstance(body["data"]["items"], list), key
assert {r["body"] for r in routes.values()}.union({"current/manifest.json", "scenarios.json"}) == documents.keys()
print(f"{len(documents)} JSON files parsed; {len(routes)} route/body mappings checked")
