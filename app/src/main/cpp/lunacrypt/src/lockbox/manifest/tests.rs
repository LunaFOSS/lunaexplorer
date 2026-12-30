use super::*;
use crate::tests::Fixture;
use lunalockbox::store::Local;
use std::{fs, os::unix::fs::symlink, time::SystemTime};

#[test]
fn only_matching_marker_tags_are_reserved() {
    let path = "dir/.luna-directory-00000000-0000-0000-0000-000000000000";
    let tag = "luna-directory:00000000-0000-0000-0000-000000000000";
    assert!(marker(path, &[tag]));
    assert!(!marker(path, &[tag, "extra"]));
    assert!(!marker(path, &[]));
}

fn with_tree(run: impl FnOnce(&Path, &mut Transfer) -> io::Result<()>) -> io::Result<()> {
    let suffix = SystemTime::now()
        .duration_since(SystemTime::UNIX_EPOCH)
        .unwrap()
        .as_nanos();
    let path = std::env::temp_dir().join(format!("lockbox-import-{}-{suffix}", std::process::id()));
    let source = path.join("source");
    fs::create_dir_all(source.join("nested"))?;
    fs::create_dir(source.join("empty"))?;
    fs::write(source.join("first"), b"early")?;
    fs::write(source.join("nested/data"), b"sample")?;
    fs::write(path.join("tags.jsonl"), b"")?;
    let base = File::open(&path)?;
    let root = directory(&base, "source")?;
    let before = path.join("tags.jsonl").metadata()?;
    let mut budget = MAX_METADATA;
    let tree = scan(
        &root,
        Some(&before),
        ("stage/", "target/"),
        TreeOptions::default(),
        &mut budget,
        &mut ImportReport::default(),
        &|_, _| Ok(()),
    )
    .unwrap();
    let manifest_path = path.join("tags.jsonl");
    let base_root = File::open("/")?;
    let manifest =
        Manifest::new(&base_root, manifest_path.to_str().unwrap(), &|_, _| Ok(())).unwrap();
    let mut t = Transfer {
        base: &base,
        source: "source",
        manifest: Some(&manifest),
        single: None,
        tree: &tree,
        root: &root,
        skip: "stage/".len(),
        verify: false,
        done: Cell::new(0),
        bytes: Cell::new(0),
        emit: &|_, _| Ok(()),
    };
    let result = run(&path, &mut t);
    fs::remove_dir_all(path)?;
    result
}

#[test]
fn plan_charges_each_distinct_label_and_every_assignment() -> io::Result<()> {
    with_tree(|path, t| {
        let manifest = path.join("tags.jsonl");
        let plan = |distinct: bool, budget: usize| {
            let mut files = Vec::new();
            let mut lines = String::new();
            for index in 0..64 {
                let name = format!("photo-{index}");
                let group = if distinct { index } else { 0 };
                let tags: Vec<_> = (0..64)
                    .map(|i| format!("artist:猫_({group}-{i})"))
                    .collect();
                lines.push_str(&serde_json::json!({"path": name, "tags": tags}).to_string());
                lines.push('\n');
                files.push(Source {
                    path: Zeroizing::new(name),
                    metadata: t.tree.files[0].metadata.clone(),
                    tags: Zeroizing::default(),
                    listed: false,
                });
            }
            files.reverse();
            fs::write(&manifest, lines).unwrap();
            let base = root().unwrap();
            let mut input =
                Manifest::new(&base, manifest.to_str().unwrap(), &|_, _| Ok(())).unwrap();
            read_rows(
                &mut input,
                &mut files,
                0,
                budget,
                &mut ImportReport::default(),
            )
        };
        assert_eq!(plan(false, 96 * 1024).unwrap().len(), 64);
        assert!(matches!(plan(true, 96 * 1024), Err(PLAN_TOO_LARGE)));
        assert!(matches!(plan(false, 24 * 1024), Err(PLAN_TOO_LARGE)));
        Ok(())
    })
}

#[test]
fn cancellation_during_catalog_validation_stops_before_reading_sources() -> io::Result<()> {
    with_tree(|_, t| {
        t.emit = &|_, _| Err(super::super::CLOSED);
        assert!(t.open(&t.tree.files[0]).is_err());
        Ok(())
    })
}

#[test]
fn checks_for_replaced_or_edited_inputs_and_intermediate_links() -> io::Result<()> {
    with_tree(|path, t| {
        let path = path.join("source");
        let source = &t.tree.files[1];
        let mut reader = t.open(source).unwrap();
        reader.read_exact(&mut [0; 6])?;
        fs::write(path.join("nested/data"), b"new")?;
        assert!(reader.read(&mut [0; 1]).is_err());
        assert!(t.open(source).is_err());
        fs::rename(path.join("nested"), path.join("other"))?;
        symlink("other", path.join("nested"))?;
        assert!(regular(t.root, "nested/data").is_err());
        symlink("other/data", path.join("link"))?;
        assert!(regular(t.root, "link").is_err());
        assert!(regular(t.root, "other/../other/data").is_err());
        Ok(())
    })
}

#[test]
fn final_eof_rechecks_the_whole_selection_before_catalog_publication() -> io::Result<()> {
    for change in ["unchanged", "early", "hidden", "manifest", "root"] {
        with_tree(|path, t| {
            let mut first = t.open(&t.tree.files[0]).unwrap();
            first.read_to_end(&mut Vec::new())?;
            let mut last = t.open(&t.tree.files[1]).unwrap();
            last.read_exact(&mut [0; 6])?;
            match change {
                "early" => fs::write(path.join("source/first"), b"changed")?,
                "hidden" => fs::write(path.join("source/empty/.hidden"), b"")?,
                "manifest" => fs::write(path.join("tags.jsonl"), b"changed")?,
                "root" => fs::rename(path.join("source"), path.join("renamed"))?,
                _ => {}
            }
            assert_eq!(
                last.read(&mut [0; 1]).is_ok(),
                change == "unchanged",
                "{change}"
            );
            Ok(())
        })?;
    }
    Ok(())
}

fn vault(fixture: &Fixture) -> Vault<Local> {
    Vault::create(
        Local::create(fixture.0.join("vault")).unwrap(),
        b"synthetic credential",
    )
    .unwrap()
}

#[test]
fn tree_modes_check_coverage_skip_links_and_preserve_source_dates() -> io::Result<()> {
    let temp = Fixture::new();
    let mut vault = vault(&temp);
    let folder = temp.0.join("source");
    let manifest = temp.0.join("tags.csv");
    fs::create_dir(&folder)?;
    fs::write(folder.join("a"), "first")?;
    fs::write(folder.join("b"), "second")?;
    fs::write(folder.join(".hidden"), "private")?;
    fs::write(&manifest, "path,tags\na,雪,雪\nabsent,x\n")?;
    let fields = [
        folder.to_str().unwrap(),
        manifest.to_str().unwrap(),
        "album",
        "album",
    ];
    let report = std::cell::RefCell::new(Vec::new());
    let emit = |row: &[u16], number: u64| {
        if !row.is_empty() {
            report
                .borrow_mut()
                .push((String::from_utf16(row).unwrap(), number));
        }
        Ok(())
    };
    let before = vault.checkpoint().unwrap().generation();
    assert_eq!(
        import(&mut vault, &fields, STRICT | EXCLUDE_HIDDEN, &emit),
        Err(MISSING_ENTRIES)
    );
    assert_eq!(
        import(&mut vault, &fields, DRY_RUN | EXCLUDE_HIDDEN, &emit),
        Ok(2)
    );
    assert_eq!(*report.borrow(), [("\0R2,1,1,1,1,1,0".to_owned(), 11)]);
    assert_eq!(vault.checkpoint().unwrap().generation(), before);
    assert!(vault.files().unwrap().is_empty());
    symlink(folder.join("a"), folder.join("alias"))?;
    assert!(import(&mut vault, &fields, 0, &emit).is_err());
    fs::write(folder.join("HEAD.LLB"), "stop")?;
    assert!(import(&mut vault, &fields, LISTED_ONLY, &emit).is_err());
    fs::remove_file(folder.join("HEAD.LLB"))?;
    report.borrow_mut().clear();
    assert_eq!(
        import(
            &mut vault,
            &fields,
            LISTED_ONLY | EXCLUDE_HIDDEN | VERIFY,
            &emit
        ),
        Ok(1)
    );
    assert_eq!(report.borrow()[0], ("\0R1,1,1,1,1,1,1".to_owned(), 5));
    assert!(
        report
            .borrow()
            .iter()
            .any(|(path, _)| path.starts_with("a\0") && path.encode_utf16().count() == 34)
    );
    assert_eq!(vault.tags("album/a").unwrap(), ["雪"]);
    assert_eq!(
        vault.files().unwrap()[0].modified(),
        Some(folder.join("a").metadata()?.modified()?)
    );
    assert_eq!(
        import(&mut vault, &fields, LISTED_ONLY | DRY_RUN, &emit),
        Err(code(Error::Conflict))
    );
    fs::remove_file(folder.join("alias"))?;
    let all = [fields[0], fields[1], "expanded", "expanded"];
    assert_eq!(import(&mut vault, &all, 0, &emit), Ok(3));
    assert!(vault.tags("expanded/.hidden").unwrap().is_empty());
    let shared = [fields[0], "", "all", "all", "author_(work)", "a b"];
    assert_eq!(import(&mut vault, &shared, EXCLUDE_HIDDEN, &emit), Ok(2));
    assert_eq!(vault.tags("all/b").unwrap().len(), 2);
    let file = folder.join("a");
    let single = [file.to_str().unwrap(), "", "single", "single", "only"];
    assert_eq!(import(&mut vault, &single, SINGLE, &emit), Ok(1));
    assert_eq!(vault.tags("single").unwrap(), ["only"]);
    Ok(())
}

#[test]
fn existing_tag_import_and_export_respect_coverage_edits_and_markers() -> io::Result<()> {
    let temp = Fixture::new();
    let mut vault = vault(&temp);
    let token = "00000000-0000-0000-0000-000000000000";
    let name = format!(".luna-directory-{token}");
    let marker = format!("luna-directory:{token}");
    let reserved = format!("album/{name}");
    let ordinary = format!("other/{name}");
    vault.add(&reserved, &[&marker], 0, io::empty()).unwrap();
    vault
        .add(&ordinary, &[&marker, "keep"], 0, io::empty())
        .unwrap();
    vault.add("album/a", &["old"], 0, io::empty()).unwrap();
    let manifest = temp.0.join("tags.json");
    let fields = [manifest.to_str().unwrap(), "album"];
    let reports = std::cell::RefCell::new(Vec::new());
    let emit = |row: &[u16], _: u64| {
        if !row.is_empty() {
            reports.borrow_mut().push(String::from_utf16(row).unwrap());
        }
        Ok(())
    };
    fs::write(&manifest, r#"{"a":["new","new"],"absent":[]}"#)?;
    assert_eq!(
        import_tags(&mut vault, &fields, STRICT, &emit),
        Err(MISSING_ENTRIES)
    );
    assert_eq!(import_tags(&mut vault, &fields, DRY_RUN, &emit), Ok(1));
    assert_eq!(*reports.borrow(), ["\0R1,1,1,0,1,0,0"]);
    assert_eq!(vault.tags("album/a").unwrap(), ["old"]);
    assert_eq!(import_tags(&mut vault, &fields, 0, &emit), Ok(1));
    assert_eq!(vault.tags("album/a").unwrap().len(), 2);
    assert_eq!(import_tags(&mut vault, &fields, 32, &emit), Ok(1));
    assert_eq!(vault.tags("album/a").unwrap(), ["old"]);
    fs::write(&manifest, r#"{"a":[]}"#)?;
    assert_eq!(import_tags(&mut vault, &fields, 64, &emit), Ok(1));
    assert!(vault.tags("album/a").unwrap().is_empty());
    fs::write(&manifest, serde_json::json!({&name:["keep"]}).to_string())?;
    assert_eq!(
        import_tags(&mut vault, &fields, 0, &emit),
        Err(INVALID_MANIFEST)
    );
    assert_eq!(
        import_tags(&mut vault, &[fields[0], "other"], 32, &emit),
        Err(INVALID_MANIFEST)
    );
    assert_eq!(vault.tags(&ordinary).unwrap().len(), 2);
    let output = temp.0.join("out.jsonl");
    let target = [output.to_str().unwrap()];
    assert_eq!(export_tags(&vault, &target, &emit), Ok(2));
    let result = fs::read_to_string(&output)?;
    assert!(!result.contains(&reserved));
    assert!(result.contains(&ordinary));
    assert!(result.contains(r#"{"path":"album/a","tags":[]}"#));
    assert_eq!(
        export_tags(&vault, &target, &emit),
        Err(code(Error::Conflict))
    );
    assert_eq!(result, fs::read_to_string(&output)?);
    Ok(())
}

#[test]
fn direct_exports_block_vaults_links_and_changes_and_discard_cancelled_writes() -> io::Result<()> {
    use std::io::Write;
    let temp = Fixture::new();
    let output = temp.0.join("export");
    let path = output.to_str().unwrap();
    assert_eq!(
        export_new(path, |f| {
            f.write_all(b"aborted").unwrap();
            Err(super::super::CLOSED)
        }),
        Err(super::super::CLOSED)
    );
    assert!(!output.exists());
    let link = temp.0.join("alias");
    symlink(&temp.0, &link)?;
    assert!(export_new(link.join("test").to_str().unwrap(), |_| panic!()).is_err());
    let head = temp.0.join("head.llb");
    assert!(
        export_new(path, |_| {
            fs::write(&head, b"x").unwrap();
            Ok(())
        })
        .is_err()
    );
    assert!(!output.exists());
    assert!(export_new(path, |_| panic!()).is_err());
    fs::remove_file(&head)?;
    assert!(
        export_new(path, |_| {
            fs::rename(&output, temp.0.join("moved")).unwrap();
            fs::write(&output, b"do not remove").unwrap();
            Ok(())
        })
        .is_err()
    );
    assert_eq!(fs::read(&output)?, b"do not remove");
    Ok(())
}

#[test]
fn a_large_export_cancels_within_a_row_and_vault_backed_manifests_are_refused() -> io::Result<()> {
    let temp = Fixture::new();
    let mut vault = vault(&temp);
    let text = "x".repeat(lunalockbox::MAX_TAG_BYTES);
    vault
        .add(
            "one",
            &[&text, &text[..4095], &text[..4094]],
            0,
            io::empty(),
        )
        .unwrap();
    let export = temp.0.join("export.jsonl");
    let checks = Cell::new(0);
    let cancel = |_: &[u16], _: u64| {
        checks.set(checks.get() + 1);
        if checks.get() >= 3 {
            Err(super::super::CLOSED)
        } else {
            Ok(())
        }
    };
    assert!(export_tags(&vault, &[export.to_str().unwrap()], &cancel).is_err());
    assert!(!export.exists());
    let manifest = temp.0.join("vault/private.jsonl");
    fs::write(&manifest, r#"{"path":"one","tags":[]}"#)?;
    assert_eq!(
        import_tags(
            &mut vault,
            &[manifest.to_str().unwrap(), ""],
            64,
            &|_, _| Ok(())
        ),
        Err(INVALID_MANIFEST)
    );
    assert_eq!(vault.tags("one").unwrap().len(), 3);
    Ok(())
}
