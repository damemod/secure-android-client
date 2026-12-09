//! Local synthetic parser benchmark. Run each named case in a fresh process.
use secure_core::{parse::parse_listing, plugin::import_manifest};
use std::{fmt::Write, hint::black_box, time::Instant};

fn main() {
    let case = std::env::args()
        .nth(1)
        .expect("html | quoted | json | many");
    let html = matches!(case.as_str(), "html" | "quoted");
    let manifest = if html {
        include_bytes!("../../examples/plugins/site-template.json").as_slice()
    } else {
        include_bytes!("../../examples/plugins/json-site-template.json").as_slice()
    };
    let manifest = import_manifest(manifest).unwrap().manifest;
    let mut doc = String::new();
    if html {
        if case == "quoted" {
            write!(doc, "<div title='{}'></div>", "x".repeat(1_000_000)).unwrap();
        }
        for i in 0..40 {
            write!(doc, "<div class='video-item'><a href='/watch?v=id{i}'></a><b class='title'>Title {i}</b></div>").unwrap();
        }
    } else if case == "json" {
        let rows: Vec<_> = (0..40)
            .map(|id| serde_json::json!({"id":id,"title":"Title"}))
            .collect();
        doc = serde_json::json!({"data":{"items":rows}}).to_string();
    } else if case == "many" {
        doc = format!("[{}0]", "0,".repeat(150_000));
    } else {
        panic!("unknown case");
    }

    let mut timings = Vec::new();
    for _ in 0..31 {
        let start = Instant::now();
        let result = parse_listing(black_box(&doc), &manifest);
        timings.push(start.elapsed().as_micros());
        if case == "many" {
            assert!(result.is_err());
        } else {
            assert_eq!(result.unwrap().len(), 40);
        }
    }
    timings.sort();
    let rss = std::fs::read_to_string("/proc/self/status")
        .ok()
        .and_then(|s| {
            s.lines()
                .find(|l| l.starts_with("VmHWM:"))
                .and_then(|l| l.split_whitespace().nth(1))
                .map(str::to_owned)
        });
    println!(
        "{case},{},31,{},{},{}",
        doc.len(),
        timings[15],
        timings[29],
        rss.as_deref().unwrap_or("unavailable")
    );
}
