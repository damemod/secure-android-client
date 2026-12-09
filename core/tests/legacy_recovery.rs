use secure_core::{plugin, storage};
use std::{fs, process::Command};

#[test]
fn malformed_input_preserves_completed_files_and_explains_retry() {
    let root = std::env::temp_dir().join(format!("legacy-malformed-export-{}", std::process::id()));
    fs::create_dir(&root).unwrap();
    let source = root.join("plugins.json");
    let destination = root.join("recovery");
    let retry_destination = root.join("recovery-retry");
    let plugin =
        plugin::import_manifest(include_bytes!("../../examples/plugins/title-sort.json")).unwrap();
    let record = serde_json::to_vec(&plugin).unwrap();
    let original = [b"[".as_slice(), &record, b",broken"].concat();
    fs::write(&source, &original).unwrap();

    let failed = Command::new(env!("CARGO_BIN_EXE_recover-plugins"))
        .arg(&source)
        .arg(&destination)
        .output()
        .unwrap();
    assert!(!failed.status.success());
    let error = String::from_utf8(failed.stderr).unwrap();
    assert!(error.contains("after 1 completed files"), "{error}");
    assert!(error.contains("malformed legacy source array"), "{error}");
    assert!(error.contains("retry with a new directory"), "{error}");
    assert!(
        error.contains(&destination.display().to_string()),
        "{error}"
    );
    let completed = fs::read(destination.join("manifest-000000.json")).unwrap();
    assert_eq!(completed, serde_json::to_vec(&plugin.manifest).unwrap());
    assert_eq!(fs::read_dir(&destination).unwrap().count(), 1);
    assert_eq!(fs::read(&source).unwrap(), original);

    let repaired_source = root.join("repaired-copy.json");
    fs::write(&repaired_source, serde_json::to_vec(&[plugin]).unwrap()).unwrap();
    let retried = Command::new(env!("CARGO_BIN_EXE_recover-plugins"))
        .arg(&repaired_source)
        .arg(&retry_destination)
        .output()
        .unwrap();
    assert!(
        retried.status.success(),
        "{}",
        String::from_utf8_lossy(&retried.stderr)
    );
    assert_eq!(
        fs::read(retry_destination.join("manifest-000000.json")).unwrap(),
        completed
    );
    assert_eq!(
        fs::read(destination.join("manifest-000000.json")).unwrap(),
        completed
    );
    assert_eq!(fs::read(&source).unwrap(), original);
    fs::remove_dir_all(root).unwrap();
}

#[test]
fn export_validated_manifests_without_restoring_consent_or_overwriting_files() {
    let root = std::env::temp_dir().join(format!("legacy-export-{}", std::process::id()));
    fs::create_dir(&root).unwrap();
    let input = root.join("plugins.json");
    let output = root.join("recovery");
    let mut first =
        plugin::import_manifest(include_bytes!("../../examples/plugins/title-sort.json")).unwrap();
    first.enabled = true;
    first.domain_confirmed = true;
    first.installation_id = "previous-installation".into();
    let mut invalid = first.clone();
    invalid.checksum.clear();
    let original = serde_json::to_vec_pretty(&[first.clone(), invalid, first.clone()]).unwrap();
    fs::write(&input, &original).unwrap();
    let run = || {
        Command::new(env!("CARGO_BIN_EXE_recover-plugins"))
            .arg(&input)
            .arg(&output)
            .output()
            .unwrap()
    };
    assert!(run().status.success());
    assert_eq!(fs::read_dir(&output).unwrap().count(), 2);
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        assert_eq!(
            fs::metadata(&output).unwrap().permissions().mode() & 0o077,
            0
        );
    }
    for entry in fs::read_dir(&output).unwrap() {
        let path = entry.unwrap().path();
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            assert_eq!(fs::metadata(&path).unwrap().permissions().mode() & 0o077, 0);
        }
        let recovered = plugin::import_manifest(&fs::read(path).unwrap()).unwrap();
        assert_eq!(recovered.checksum, first.checksum);
        assert!(
            !recovered.enabled
                && !recovered.domain_confirmed
                && recovered.installation_id.is_empty()
        );
    }
    let snapshot = || {
        let mut files: Vec<_> = fs::read_dir(&output)
            .unwrap()
            .map(|entry| {
                let entry = entry.unwrap();
                (entry.file_name(), fs::read(entry.path()).unwrap())
            })
            .collect();
        files.sort();
        files
    };
    let before_retry = snapshot();
    assert!(!run().status.success());
    assert_eq!(snapshot(), before_retry);
    assert_eq!(fs::read(&input).unwrap(), original);
    fs::write(&input, [original.as_slice(), b" garbage"].concat()).unwrap();
    assert!(storage::load_plugins(&root).is_err());
    assert!(!root.join("source-registry.json").exists());
    fs::remove_dir_all(&root).unwrap();
}

#[test]
fn checksum_mismatch_blocks_automatic_registry_publication_but_allows_preview() {
    let root =
        std::env::temp_dir().join(format!("legacy-checksum-recovery-{}", std::process::id()));
    fs::create_dir(&root).unwrap();
    let input = root.join("plugins.json");
    let valid =
        plugin::import_manifest(include_bytes!("../../examples/plugins/title-sort.json")).unwrap();
    let mut invalid = valid.clone();
    invalid.manifest.id = "other.example".into();

    for entries in [vec![valid.clone(), invalid.clone()], vec![invalid.clone()]] {
        let original = serde_json::to_vec(&entries).unwrap();
        fs::write(&input, &original).unwrap();
        assert!(storage::load_plugins(&root)
            .unwrap_err()
            .to_string()
            .contains("checksum mismatch"));
        assert!(!root.join("source-registry.json").exists());
        assert_eq!(fs::read(&input).unwrap(), original);
        let preview =
            serde_json::to_value(storage::recovery::inspect_registry(&root).unwrap()).unwrap();
        let rows = preview["rows"].as_array().unwrap();
        assert_eq!(rows.len(), entries.len());
        assert_eq!(rows.last().unwrap()["status"], "incompatible");
        if entries.len() == 2 {
            assert_eq!(rows[0]["status"], "review");
        }
    }
    fs::remove_dir_all(root).unwrap();
}

#[test]
fn over_capacity_distinct_library_is_not_partially_activated() {
    use std::io::{BufWriter, Write};
    let root = std::env::temp_dir().join(format!("legacy-capacity-{}", std::process::id()));
    fs::create_dir(&root).unwrap();
    let path = root.join("plugins.json");
    let mut writer = BufWriter::new(fs::File::create(&path).unwrap());
    writer.write_all(b"[").unwrap();
    let mut item =
        plugin::import_manifest(include_bytes!("../../examples/plugins/title-sort.json")).unwrap();
    item.manifest.description = "x".repeat(290);
    let mut written = 1;
    let mut id = 0;
    while written < 8 * 1024 * 1024 + 1024 {
        item.manifest.id = format!("org.example.item-{id}");
        item.checksum = plugin::checksum(&serde_json::to_vec(&item.manifest).unwrap());
        if id != 0 {
            writer.write_all(b",").unwrap();
            written += 1;
        }
        let bytes = serde_json::to_vec(&item).unwrap();
        writer.write_all(&bytes).unwrap();
        written += bytes.len();
        id += 1;
    }
    writer.write_all(b"]").unwrap();
    writer.flush().unwrap();
    assert!(storage::load_plugins(&root)
        .unwrap_err()
        .to_string()
        .contains("recover-plugins"));
    assert!(!root.join("source-registry.json").exists());
    let mut verified = 0;
    storage::visit_legacy_plugins(fs::File::open(&path).unwrap(), |_, compatible| {
        assert!(compatible);
        verified += 1;
        Ok(())
    })
    .unwrap();
    assert_eq!(verified, id);
    fs::remove_dir_all(root).unwrap();
}

#[test]
fn incompatible_legacy_record_is_recoverable_but_never_installed() {
    let root = std::env::temp_dir().join(format!("legacy-incompatible-{}", std::process::id()));
    fs::create_dir(&root).unwrap();
    let mut item =
        plugin::import_manifest(include_bytes!("../../examples/plugins/site-template.json"))
            .unwrap();
    let rules = &mut item.manifest.site.as_mut().unwrap().selectors;
    let mut badge = rules["cardTitle"].clone();
    badge.selector = "div[data-season=1.5]".into();
    rules.insert("cardBadge".into(), badge);
    item.checksum = plugin::checksum(&serde_json::to_vec(&item.manifest).unwrap());
    let input = root.join("plugins.json");
    let output = root.join("export");
    let bytes = serde_json::to_vec(&[&item]).unwrap();
    fs::write(&input, &bytes).unwrap();
    assert!(storage::load_plugins(&root)
        .unwrap_err()
        .to_string()
        .contains("requires review"));
    assert!(!root.join("source-registry.json").exists());
    assert!(Command::new(env!("CARGO_BIN_EXE_recover-plugins"))
        .arg(&input)
        .arg(&output)
        .status()
        .unwrap()
        .success());
    let manifest = fs::read(output.join("needs-review-000000.json")).unwrap();
    assert_eq!(manifest, serde_json::to_vec(&item.manifest).unwrap());
    assert!(plugin::import_manifest(&manifest).is_err());
    assert_eq!(fs::read(&input).unwrap(), bytes);
    fs::remove_dir_all(root).unwrap();
}
