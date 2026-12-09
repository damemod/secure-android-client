use secure_core::{parse::parse_listing, plugin::import_manifest};
use serde_json::{json, Value};

#[test]
fn display_aliases_only_fill_missing_fields_in_the_same_row() {
    let mut m: Value = serde_json::from_str(include_str!(
        "../../examples/plugins/json-site-template.json"
    ))
    .unwrap();
    m["site"]["selectors"]["cardTitle"]["selector"] = json!("/meta/name");
    m["site"]["field_aliases"] = json!({"cardTitle":["/legacy~1name","/old"]});
    let load = |m: &Value| import_manifest(m.to_string().as_bytes());
    let rows = json!({"data":{"items":[
        {"id":1,"meta":{"name":"Primary"},"old":"Earlier"},
        {"id":2,"meta":{},"legacy/name":"Alias","old":"Older"},
        {"id":3,"meta":null,"old":"Not used"},
        {"id":4,"meta":{"name":null},"old":"Not used"},
        {"id":5,"meta":{"name":[]},"old":"Not used"},
        {"id":6,"old":"Last"}
    ]}});
    let cards = parse_listing(&rows.to_string(), &load(&m).unwrap().manifest).unwrap();
    assert_eq!(
        cards.iter().map(|c| c.title.as_str()).collect::<Vec<_>>(),
        ["Primary", "Alias", "Last"]
    );
    for bad in [
        json!({"cardId":["/old"]}),
        json!({"playerUrl":["/old"]}),
        json!({"cardTitle":["/old","/old"]}),
        json!({"cardTitle":["/bad~2"]}),
    ] {
        m["site"]["field_aliases"] = bad;
        assert!(load(&m).is_err());
    }
}
