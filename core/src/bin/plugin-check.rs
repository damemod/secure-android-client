//! Exercise the installed parser on local plugin and response fixtures.
//! No network operation, authorization, plugin installation, or raw output.
#[cfg(feature = "authoring-schema")]
#[path = "plugin_check/layout_patch.rs"]
mod layout_patch;
#[cfg(feature = "authoring-schema")]
#[path = "plugin_check/pages.rs"]
mod pages;
mod shared;

use secure_core::{
    parse,
    plugin::{self, MANIFEST_BYTES},
};
use serde_json::{json, Value};
use std::{env, ffi::OsStr, io::Read, path::Path, process::ExitCode};

fn input(path: &Path, limit: usize) -> Result<Vec<u8>, &'static str> {
    let file = shared::open_regular(path)?;
    let mut data = Vec::new();
    file.take((limit + 1) as u64)
        .read_to_end(&mut data)
        .map_err(|_| "input unavailable")?;
    if data.len() > limit {
        return Err("input exceeds limit");
    }
    Ok(data)
}

fn validate(path: &Path) -> Result<Value, Value> {
    let raw = input(path, MANIFEST_BYTES).map_err(|reason| {
        if reason == "input exceeds limit" {
            json!(plugin::ImportDiagnostic::too_large())
        } else {
            json!({"ok":false,"code":"input_error","reason":reason})
        }
    })?;
    plugin::diagnose_import(&raw)
        .map(|_| json!({"ok":true}))
        .map_err(|diagnostic| json!(diagnostic))
}

fn diagnose(args: &[std::ffi::OsString]) -> Result<(), &'static str> {
    if args.len() != 3 && args.len() != 4 {
        return Err("invalid arguments; run plugin-check --help for usage");
    }
    let installed = plugin::import_manifest(&input(Path::new(&args[0]), MANIFEST_BYTES)?)
        .map_err(|_| "manifest rejected")?;
    let site = installed
        .manifest
        .site
        .as_ref()
        .ok_or("expected a site plugin")?;
    let operation = args[1].to_str().ok_or("unknown operation")?;
    if operation == "related" {
        if args.len() != 4 {
            return Err("related requires an origin ID");
        }
        if !site.endpoints.contains_key("related") {
            return Err("related endpoint unavailable");
        }
        if !args[3].to_str().is_some_and(valid_related_id) {
            return Err("invalid related work identity");
        }
    } else if args.len() != 3 {
        return Err("invalid arguments; run plugin-check --help for usage");
    }
    let bytes = input(Path::new(&args[2]), 8 * 1024 * 1024)?;
    let body = std::str::from_utf8(&bytes).map_err(|_| "invalid UTF-8")?;
    let counts = match operation {
        "home" => {
            let home = parse::parse_home(body, &installed.manifest).map_err(|_| "home rejected")?;
            serde_json::json!({"cards":home.cards.len(),"category_labels":home.category_labels.len(),"announcements":home.announcements.len()})
        }
        "listing" => {
            let rows =
                parse::parse_listing(body, &installed.manifest).map_err(|_| "listing rejected")?;
            serde_json::json!({"cards":rows.len()})
        }
        "related" => {
            let rows =
                parse::parse_listing(body, &installed.manifest).map_err(|_| "related rejected")?;
            let origin = args[3].to_str().ok_or("invalid related work identity")?;
            let invalid = rows.iter().filter(|row| !valid_related_id(&row.id)).count();
            let current = rows.iter().filter(|row| row.id == origin).count();
            json!({"parsed":rows.len(),"invalid_ids":invalid,"current_work":current,
                "eligible":rows.len() - invalid - current})
        }
        "detail" => {
            let detail =
                parse::parse_detail(body, &installed.manifest).map_err(|_| "detail rejected")?;
            if let Some(blocks) = detail.article_blocks {
                serde_json::json!({"article_blocks":blocks.len()})
            } else {
                serde_json::json!({"media":detail.sources.len(),"episodes":detail.episodes.len(),"recommendations":detail.recommendations.len(),"legacy_labels":detail.related.len()})
            }
        }
        _ => return Err("unknown operation"),
    };
    println!("{counts}");
    Ok(())
}

// Mirror ListingEndpoint.kt's current-work filtering without printing IDs.
fn valid_related_id(id: &str) -> bool {
    (1..=128).contains(&id.len())
        && id
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'_' | b'-'))
}
fn main() -> ExitCode {
    let args: Vec<_> = env::args_os().skip(1).collect();
    if args.as_slice() == [OsStr::new("--help")] || args.as_slice() == [OsStr::new("-h")] {
        println!("plugin-check validate MANIFEST\nplugin-check MANIFEST home|listing|detail DOCUMENT\nplugin-check MANIFEST related DOCUMENT ORIGIN_ID\nplugin-check settings-defaults");
        #[cfg(feature = "authoring-schema")]
        println!("plugin-check manifest-schema\nplugin-check sample-manifests\nplugin-check compile-intent INTENT\nplugin-check page-plan-schema\nplugin-check check-pages LOCAL_DRAFT\nplugin-check compile-local-pages LOCAL_DRAFT\nplugin-check detail-layout-patch-schema\nplugin-check expand-detail-layout MANIFEST PATCH\nplugin-check check-article ARTICLE_DRAFT DOCUMENT\nplugin-check article-draft-schema");
        return ExitCode::SUCCESS;
    }
    #[cfg(feature = "authoring-schema")]
    if args.as_slice() == [OsStr::new("article-draft-schema")] {
        println!(
            "{}",
            json!(schemars::schema_for!(parse::article::ArticleRecipe))
        );
        return ExitCode::SUCCESS;
    }
    #[cfg(feature = "authoring-schema")]
    if let [command, spec, document] = args.as_slice() {
        if command == OsStr::new("check-article") {
            use parse::article::{project, ArticleRecipe, DOCUMENT_BYTES, DRAFT_BYTES};
            let invalid = || json!({"ok":false,"code":"article_rejected"});
            let result = input(Path::new(spec), DRAFT_BYTES)
                .ok()
                .and_then(|raw| serde_json::from_slice::<ArticleRecipe>(&raw).ok())
                .and_then(|recipe| {
                    let body = input(Path::new(document), DOCUMENT_BYTES).ok()?;
                    project(&recipe, std::str::from_utf8(&body).ok()?).ok()
                });
            return match result {
                Some(article) => {
                    println!(
                        "{}",
                        json!({"ok":true,"draft":true,"blocks":article.blocks.len()})
                    );
                    ExitCode::SUCCESS
                }
                None => {
                    println!("{}", invalid());
                    ExitCode::from(2)
                }
            };
        }
    }
    #[cfg(feature = "authoring-schema")]
    if args.as_slice() == [OsStr::new("detail-layout-patch-schema")] {
        println!("{}", layout_patch::schema());
        return ExitCode::SUCCESS;
    }
    #[cfg(feature = "authoring-schema")]
    if let [command, manifest, patch] = args.as_slice() {
        if command == OsStr::new("expand-detail-layout") {
            let unavailable = |_| json!({"ok":false,"code":"input_error"});
            let result = input(Path::new(manifest), MANIFEST_BYTES)
                .map_err(unavailable)
                .and_then(|base| {
                    input(Path::new(patch), layout_patch::BYTES)
                        .map_err(unavailable)
                        .and_then(|edits| layout_patch::expand(&base, &edits))
                });
            return match result {
                Ok(bytes) => {
                    println!(
                        "{}",
                        String::from_utf8(bytes).expect("serialized JSON is UTF-8")
                    );
                    ExitCode::SUCCESS
                }
                Err(report) => {
                    eprintln!("{report}");
                    ExitCode::from(2)
                }
            };
        }
    }
    #[cfg(feature = "authoring-schema")]
    if args.as_slice() == [OsStr::new("page-plan-schema")] {
        println!("{}", pages::schema());
        return ExitCode::SUCCESS;
    }
    #[cfg(feature = "authoring-schema")]
    if let [command, path] = args.as_slice() {
        type PageCommand = fn(&[u8]) -> Result<Value, Value>;
        let operation: Option<PageCommand> = match command.to_str() {
            Some("check-pages") => Some(pages::check),
            Some("compile-local-pages") => Some(pages::compile_local),
            _ => None,
        };
        if let Some(operation) = operation {
            let result = input(Path::new(path), pages::BYTES)
                .map_err(|reason| json!({"ok":false,"code":reason}))
                .and_then(|raw| operation(&raw));
            return match result {
                Ok(report) => {
                    println!("{report}");
                    ExitCode::SUCCESS
                }
                Err(report) => {
                    println!("{report}");
                    ExitCode::from(2)
                }
            };
        }
    }
    #[cfg(feature = "authoring-schema")]
    if let [command, path] = args.as_slice() {
        if command == OsStr::new("compile-intent") {
            return match input(Path::new(path), MANIFEST_BYTES)
                .and_then(|raw| plugin::compile_intent(&raw))
            {
                Ok(manifest) => {
                    println!(
                        "{}",
                        serde_json::to_string_pretty(&manifest).expect("manifest JSON")
                    );
                    ExitCode::SUCCESS
                }
                Err(reason) => {
                    eprintln!("{reason}");
                    ExitCode::from(2)
                }
            };
        }
    }
    #[cfg(feature = "authoring-schema")]
    if args.as_slice() == [OsStr::new("manifest-schema")] {
        let schema = plugin::authoring_schema();
        println!(
            "{}",
            serde_json::to_string_pretty(&schema).expect("schema is serializable")
        );
        return ExitCode::SUCCESS;
    }
    #[cfg(feature = "authoring-schema")]
    if args.as_slice() == [OsStr::new("sample-manifests")] {
        let samples =
            plugin::authoring_samples().expect("built-in examples must pass import validation");
        println!(
            "{}",
            serde_json::to_string_pretty(&samples).expect("examples are serializable")
        );
        return ExitCode::SUCCESS;
    }
    if args.as_slice() == [OsStr::new("settings-defaults")] {
        let defaults = serde_json::to_string_pretty(&secure_core::model::Settings::default())
            .expect("default settings are serializable");
        println!("{defaults}");
        return ExitCode::SUCCESS;
    }
    if let [command, path] = args.as_slice() {
        if command == OsStr::new("validate") {
            return match validate(Path::new(path)) {
                Ok(report) => {
                    println!("{report}");
                    ExitCode::SUCCESS
                }
                Err(report) => {
                    println!("{report}");
                    ExitCode::from(2)
                }
            };
        }
    }
    if let Err(message) = diagnose(&args) {
        eprintln!("{message}");
        return ExitCode::from(2);
    }
    ExitCode::SUCCESS
}
