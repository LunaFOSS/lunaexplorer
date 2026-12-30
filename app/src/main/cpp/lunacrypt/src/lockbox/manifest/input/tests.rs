// Adapted from LunaLockbox CLI 7ddc5b1, GPL-3.0-only.
use super::*;

fn parse(ext: &str, mut bytes: &[u8]) -> Result<Vec<Row>> {
    let mut rows = Rows::new(ext, &mut bytes)?;
    let mut out = Vec::new();
    let mut number = 0;
    while let Some(row) = rows.next(&mut bytes, &mut number)? {
        out.push(row);
    }
    Ok(out)
}

#[test]
fn exact_labels_across_formats() -> Result<()> {
    let expected = vec![
        (
            "déj,à".into(),
            vec!["a,b".into(), " blue sky ".into(), "雪\"".into()],
        ),
        ("other".into(), vec![]),
    ];
    for (ext, content) in [
        (
            "jsonl",
            "\r\n{\"path\":\"déj,à\",\"tags\":[\"a,b\",\" blue sky \",\"雪\\\"\"]}\r\n{\"tags\":[],\"path\":\"other\"}",
        ),
        (
            "JSON",
            "[\n{\"path\":\"déj,à\",\n\"tags\":[\"a,b\",\" blue sky \",\"雪\\\"\"]}, {\"path\": \"other\", \"tags\":[]}]\n",
        ),
        (
            "json",
            r#"{"déj,à":["a,b", " blue sky ", "\u96ea\""], "other":[]}"#,
        ),
        (
            "CSV",
            "path,tags\n\"déj,à\",\"a,b\", blue sky ,\"雪\"\"\"\r\nother,",
        ),
        (
            "tsv",
            "path\ttag\n\ndéj,à\ta,b\t blue sky \t\"雪\"\"\"\nother\n",
        ),
        (
            "txt",
            "déj,à\ta,b tag=\" blue sky \" tag=\"雪\\\"\"\nother\t\n",
        ),
    ] {
        let input = format!("\u{feff}{content}");
        assert_eq!(parse(ext, input.as_bytes())?, expected, "{ext}");
    }
    assert_eq!(
        parse("csv", b"\"path\",tags")?,
        [("path".into(), vec!["tags".into()])]
    );
    Ok(())
}

#[test]
fn malformed_manifests_do_not_silently_drop_rows() {
    for input in [
        "null",
        r#"["a",["x"]]"#,
        r#"{"path":"a"}"#,
        r#"{"tags":[]}"#,
        r#"{"path":"a","tags":"x"}"#,
        r#"{"path":"a","tags":[1]}"#,
        r#"{"path":"a","tags":["x",]}"#,
        r#"{"path":"a","tags":[],"name":"b"}"#,
        r#"{"path":"a","path":"b","tags":[]}"#,
        r#"{"path":"a","tags":[],"tags":[]}"#,
        r#"{"path":"a","tags":[]}{}"#,
        "{\"path\":\n\"a\",\"tags\":[]}",
    ] {
        assert!(parse("jsonl", input.as_bytes()).is_err(), "{input}");
    }
    for input in [
        "",
        "[]{}",
        "[] x",
        r#"{"a":[],}"#,
        r#"{"a":[] "b":[]}"#,
        r#"[{"path":"x","tags":[]},]"#,
        r#"{"a":["x"]"#,
        r#"[{"path":"a","tags":[]}"#,
    ] {
        assert!(parse("json", input.as_bytes()).is_err(), "{input}");
    }
    for input in ["a,\"b", "a,b\"", "a,\"b\"c", "a,\"b\nc\""] {
        assert!(parse("csv", input.as_bytes()).is_err(), "{input}");
    }
    assert!(parse("txt", b"a\tb\nwithout tab").is_err());
    assert!(parse("jsonl", b"{\"path\":\"\xff\",\"tags\":[]}").is_err());
}

#[test]
fn json_rows_can_exceed_the_text_line_budget_but_fields_and_counts_are_bounded() -> Result<()> {
    let text = "x".repeat(lunalockbox::MAX_TAG_BYTES);
    let n = MAX_LINE / text.len() + 1;
    let json = serde_json::json!({"path":"x","tags":vec![text.as_str(); n]}).to_string();
    assert!(json.len() > MAX_LINE);
    assert_eq!(parse("jsonl", json.as_bytes())?[0].1.len(), n);
    let long = format!(r#"{{"a":["{text}x"]}}"#);
    assert!(matches!(
        parse("json", long.as_bytes()),
        Err(Error::TooLarge)
    ));
    let many = format!(r#"{{"a":[{}"y"]}}"#, r#""x","#.repeat(MAX_TAGS));
    assert!(matches!(
        parse("json", many.as_bytes()),
        Err(Error::TooLarge)
    ));
    assert!(matches!(
        parse("csv", &vec![b'x'; MAX_LINE + 1]),
        Err(Error::TooLarge)
    ));
    Ok(())
}
