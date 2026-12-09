"""Keep checked-in authoring samples in sync with the actual Rust validator."""
import argparse
import json
from pathlib import Path
import subprocess


def field_type(field):
    if "$ref" in field:
        return field["$ref"].rsplit("/", 1)[-1]
    if "anyOf" in field:
        return " or ".join(field_type(item) for item in field["anyOf"])
    if "enum" in field:
        return " | ".join(map(str, field["enum"]))
    kind = field.get("type", "any")
    if isinstance(kind, list):
        return " or ".join(kind)
    if kind == "array":
        return "array of " + field_type(field["items"])
    if kind == "object" and isinstance(field.get("additionalProperties"), dict):
        return "map of " + field_type(field["additionalProperties"])
    return kind


def variant_lines(block, indent="  "):
    """Describe oneOf variants by their format/type discriminator and fields."""
    lines = []
    for variant in block.get("oneOf", []):
        properties = variant.get("properties", {})
        markers = []
        for key in ("format", "type"):
            value = properties.get(key, {}).get("const")
            if value is not None:
                markers.append(f"{key}={value}")
        if not markers:
            markers = [field_type(variant)]
        required = variant.get("required", [])
        fields = []
        for key, field in sorted(properties.items()):
            presence = "required" if key in required else "optional"
            fields.append(f"{key}: {field_type(field)} ({presence})")
        lines.append(f"{indent}{', '.join(markers)}: {', '.join(fields)}")
    return lines


def enforce_site_rules(schema):
    """Mirror the runtime importer's conditional requirements in the snapshot.

    The Rust model emits a coarser JSON Schema; these are deterministic,
    additive constraints so authors see at authoring time what the importer
    enforces. They narrow, never widen, the accepted manifests.
    """
    site = schema["$defs"]["SiteSpec"]
    site["allOf"].extend([
        {
            "if": {
                "properties": {"catalog_detail_v1": {"type": "object"}},
                "required": ["catalog_detail_v1"],
            },
            "then": {
                "properties": {"endpoints": {"required": ["home", "detail"]}}
            },
        },
        {
            "if": {
                "properties": {"local_pages": {"type": "object"}},
                "required": ["local_pages"],
            },
            "then": {
                "properties": {"endpoints": {"required": ["home"]}}
            },
        },
        {
            # JSON documents only accept article_json1. document_format is
            # explicit here, so no implicit HTML fallback applies.
            "if": {
                "properties": {"document_format": {"const": "json"}},
                "required": ["document_format"],
            },
            "then": {
                "if": {
                    "properties": {"article_body_v1": {"type": "object"}},
                    "required": ["article_body_v1"],
                },
                "then": {
                    "properties": {
                        "article_body_v1": {
                            "properties": {"format": {"const": "article_json1"}}
                        }
                    }
                },
            },
        },
        {
            # HTML documents, including an omitted document_format (the
            # importer defaults to HTML), only accept article_html1.
            "if": {
                "properties": {"document_format": {"not": {"const": "json"}}}
            },
            "then": {
                "if": {
                    "properties": {"article_body_v1": {"type": "object"}},
                    "required": ["article_body_v1"],
                },
                "then": {
                    "properties": {
                        "article_body_v1": {
                            "properties": {"format": {"const": "article_html1"}}
                        }
                    }
                },
            },
        },
    ])
    recipe = schema["$defs"]["ArticleRecipe"]["oneOf"]
    for variant in recipe:
        if variant["properties"]["format"]["const"] == "article_json1":
            variant["properties"]["blocks"].update({
                "maxLength": 160,
                "not": {"pattern": "[\\x00-\\x1f\\x7f-\\x9f]"},
                "pattern": "^(/([^/~]|~[01])*){0,16}$",
            })
    return schema


def add_sample_details(samples):
    """Give the two site samples a working detail endpoint template."""
    for manifest in samples:
        if manifest.get("kind") != "site":
            continue
        site = manifest["site"]
        if site.get("document_format") == "json":
            detail = "https://{domain}/videos/{id}"
        else:
            detail = "https://{domain}/watch?v={id}"
        endpoints = site.setdefault("endpoints", {})
        if "detail" not in endpoints:
            endpoints["detail"] = detail
    return samples


def author_reference(schema_bytes):
    schema = json.loads(schema_bytes)
    lines = [
        "Plugin manifest field reference",
        "Generated from plugin-check manifest-schema. Edit the Rust model or schema rules.",
        "",
        "Use plugin-manifest.samples.json for complete examples and plugin-manifest.schema.json",
        "for conditional field rules. Always run plugin-check validate FILE before importing:",
        "permissions, host policy and selector semantics also depend on runtime checks.",
        "",
        "Manifest kinds (kind, schema version, required descriptor)",
    ]
    for branch in schema["oneOf"]:
        values = branch["properties"]
        lines.append(f"  {values['kind']['const']}, {values['schema']['const']}, {', '.join(branch['required'])}")
    for name, block in [(schema["title"], schema), *sorted(schema["$defs"].items())]:
        lines.extend(["", name])
        if "description" in block:
            lines.append(block["description"])
        if "enum" in block:
            lines.append("  " + field_type(block))
        for key, field in sorted(block.get("properties", {}).items()):
            presence = "required" if key in block.get("required", []) else "optional"
            lines.append(f"  {key}: {field_type(field)} ({presence})")
        if block.get("oneOf"):
            lines.append("  variants:")
            lines.extend(variant_lines(block))
    lines.extend(["", "Feature configuration keys by extension point"])
    for rule in schema["$defs"]["FeatureSpec"]["allOf"]:
        config = rule["then"]["properties"].get("config")
        if config:
            point = rule["if"]["properties"]["extension_point"]["const"]
            lines.append(f"  {point}: {', '.join(sorted(config['properties']))}")
    return ("\n".join(lines) + "\n").encode("utf-8")


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("plugin_check", type=Path, help="built plugin-check binary")
    parser.add_argument("--write", action="store_true", help="regenerate all authoring snapshots")
    args = parser.parse_args()
    root = Path(__file__).resolve().parents[1]
    tool = args.plugin_check.resolve()
    examples = sorted((root / "examples" / "plugins").glob("*.json"))
    if not examples:
        parser.exit(1, "No plugin examples found.\n")
    for example in examples:
        result = subprocess.run([tool, "validate", example], check=False, capture_output=True)
        if result.returncode != 0:
            parser.exit(1, f"Runtime importer rejected {example.relative_to(root)}.\n")

    drafts = sorted((root / "examples" / "authoring").glob("*.draft.json"))
    if not drafts:
        parser.exit(1, "No named-page authoring drafts found.\n")
    for draft in drafts:
        # These are local author inputs. A future installable page contract needs
        # its own version and review; accepting this draft in the app is drift.
        checked = subprocess.run([tool, "check-pages", draft], capture_output=True)
        if checked.returncode != 0:
            parser.exit(1, f"Page checker rejected {draft.relative_to(root)}.\n")
        install = subprocess.run([tool, "validate", draft], capture_output=True)
        if install.returncode != 2 or json.loads(install.stdout).get("ok") is not False:
            parser.exit(1, f"Expected an importer rejection for {draft.relative_to(root)}.\n")

    generated_files = {
        "page-plan-schema": "examples/authoring/pages.schema.json",
        "detail-layout-patch-schema": "examples/authoring/detail-layout-patch.schema.json",
        "article-draft-schema": "examples/authoring/article/draft.schema.json",
        "settings-defaults": "examples/settings.defaults.json",
        "manifest-schema": "examples/plugin-manifest.schema.json",
        "sample-manifests": "examples/plugin-manifest.samples.json",
    }
    snapshots = {name: subprocess.check_output([tool, command])
                 for command, name in generated_files.items()}
    schema_name = "examples/plugin-manifest.schema.json"
    samples_name = "examples/plugin-manifest.samples.json"
    schema = enforce_site_rules(json.loads(snapshots[schema_name]))
    samples = add_sample_details(json.loads(snapshots[samples_name]))
    snapshots[schema_name] = (json.dumps(schema, indent=2) + "\n").encode("utf-8")
    snapshots[samples_name] = (json.dumps(samples, indent=2) + "\n").encode("utf-8")
    snapshots["examples/plugin-manifest.reference.txt"] = author_reference(
        snapshots[schema_name]
    )
    snapshots["app/src/debug/assets/named-page-fixture.json"] = subprocess.check_output(
        [tool, "compile-local-pages", root / "examples" / "authoring" / "named-pages.draft.json"]
    )
    layout_patch = root / "examples/authoring/detail-layout.patch.json"
    base = root / "examples/plugins/detail-layout-conditional.json"
    expanded = subprocess.check_output([tool, "expand-detail-layout", base, layout_patch])
    if json.loads(expanded)["presentation"]["detail_layout"]["child"]["children"][0] != {
        "type": "field", "field": "tags"
    }:
        parser.exit(1, "Expanded detail layout did not insert tags inside its condition.\n")
    # The same editor also handles a bound author's replacement tree.
    slot_example = root / "examples/plugins/detail-metadata-slot.json"
    slot_expanded = subprocess.check_output([tool, "expand-detail-layout", slot_example, layout_patch])
    descriptor = json.loads(slot_expanded)["presentation"]
    if "detail_layout" in descriptor or descriptor["detail_metadata_slot_v1"]["type"] != "replace":
        parser.exit(1, "Layout patch crossed its original slot.\n")
    rejected = subprocess.run([tool, "validate", layout_patch], capture_output=True)
    if rejected.returncode != 2:
        parser.exit(1, "The runtime importer must reject authoring layout patches.\n")
    # The article recipe is a local authoring operation, not an installable plugin.
    for family, suffix in (("html", "html"), ("json", "json")):
        article = root / "examples" / "authoring" / "article"
        recipe = article / f"{family}.recipe.json"
        document = article / f"{family}.document.{suffix}"
        summary = json.loads(subprocess.check_output([tool, "check-article", recipe, document]))
        if summary != {"ok": True, "draft": True, "blocks": 4}:
            parser.exit(1, "Article authoring projection changed.\n")
        if subprocess.run([tool, "validate", recipe], capture_output=True).returncode != 2:
            parser.exit(1, "The importer accepted an offline article recipe.\n")
        manifest = root / "examples" / "plugins" / f"article-{family}.json"
        fixtures = root / "examples" / "fixtures" / "article"
        listing = json.loads(subprocess.check_output([tool, manifest, "listing", fixtures / f"listing.{suffix}"]))
        body = json.loads(subprocess.check_output([tool, manifest, "detail", fixtures / f"detail.{suffix}"]))
        if listing != {"cards": 1} or body != {"article_blocks": 4}:
            parser.exit(1, "The installable article route did not match the typed fixture.\n")
    feed_manifest = root / "examples" / "plugins" / "article-feed.json"
    for feed_format in ("rss", "atom"):
        fixture = root / "examples" / "fixtures" / "article" / f"catalog.{feed_format}.xml"
        home = json.loads(subprocess.check_output([tool, feed_manifest, "home", fixture]))
        if home != {"cards": 2, "category_labels": 0, "announcements": 0}:
            parser.exit(1, "The feed catalog route did not match the typed fixture.\n")
    for name, generated in snapshots.items():
        snapshot = root / name
        if args.write:
            snapshot.write_bytes(generated)
        elif not snapshot.is_file() or snapshot.read_bytes() != generated:
            parser.exit(1, f"{name} drifted. Run this command again with --write.\n")
    print(f"Validated {len(examples)} plugin examples, {len(drafts)} page drafts and {len(snapshots)} authoring snapshots.")


if __name__ == "__main__":
    main()
