// Bound work before html5ever allocates a DOM. In the pinned tokenizer,
// finishing an attribute scans the existing attributes on its token.
pub(super) const MAX_MARKUP_STARTS: usize = 20_000;
const MAX_ATTRIBUTES_PER_TAG: u16 = 128;
const MAX_DOCUMENT_ATTRIBUTE_STARTS: usize = 32_000;

#[derive(Clone, Copy)]
enum State {
    Tag,
    Before,
    Name,
    AfterName,
    Value,
    SingleQuoted,
    DoubleQuoted,
    Unquoted,
}

const STATES: [State; 8] = [
    State::Tag,
    State::Before,
    State::Name,
    State::AfterName,
    State::Value,
    State::SingleQuoted,
    State::DoubleQuoted,
    State::Unquoted,
];

fn space(b: u8) -> bool {
    matches!(b, b' ' | b'\t' | b'\r' | b'\n' | 0x0c)
}

impl State {
    // Only mirror delimiters that change the tokenizer's tag/attribute
    // states. Entities inside values contribute text, not delimiters.
    fn step(self, b: u8) -> Option<(Self, bool)> {
        use State::*;
        let next = match self {
            SingleQuoted if b == b'\'' => Before,
            DoubleQuoted if b == b'"' => Before,
            SingleQuoted | DoubleQuoted => self,
            _ if b == b'>' => return None,
            Value if b == b'\'' => SingleQuoted,
            Value if b == b'"' => DoubleQuoted,
            Value if space(b) => Value,
            Value => Unquoted,
            Unquoted if space(b) => Before,
            Unquoted => Unquoted,
            _ if b == b'/' => Before,
            Tag if space(b) => Before,
            Tag => Tag,
            Name | AfterName if b == b'=' => Value,
            Name if space(b) => AfterName,
            Name => Name,
            Before | AfterName if space(b) => self,
            Before | AfterName => return Some((Name, true)),
        };
        Some((next, false))
    }
}

pub(super) fn within_budget(input: &str) -> bool {
    let bytes = input.as_bytes();
    // Begin a candidate at every raw tag opener. This deliberately counts
    // tag-shaped text too, without trusting guessed comment/script states.
    // Candidates in the same state have the same future; keep the largest
    // attribute count. Thus even overlapping candidates cost O(input bytes).
    let mut active = [0u16; STATES.len()];
    let mut starts = 0;
    let mut attributes = 0;
    let mut i = 0;
    while i < bytes.len() {
        let b = bytes[i];
        if b == b'<' {
            starts += 1;
            if starts > MAX_MARKUP_STARTS {
                return false;
            }
        }
        if active != [0; STATES.len()] {
            let mut next = [0; STATES.len()];
            let mut began_attribute = false;
            for (state, count) in STATES.into_iter().zip(active) {
                if count == 0 {
                    continue;
                }
                if let Some((state, begins)) = state.step(b) {
                    let count = count + u16::from(begins);
                    if count > MAX_ATTRIBUTES_PER_TAG + 1 {
                        return false;
                    }
                    began_attribute |= begins;
                    next[state as usize] = next[state as usize].max(count);
                }
            }
            if began_attribute {
                // The tokenizer starts at most one attribute on a byte, so
                // counting a possible start once per byte is an upper bound.
                attributes += 1;
                if attributes > MAX_DOCUMENT_ATTRIBUTE_STARTS {
                    return false;
                }
            }
            active = next;
        }
        if b.is_ascii_alphabetic()
            && ((i >= 1 && bytes[i - 1] == b'<') || (i >= 2 && &bytes[i - 2..i] == b"</"))
        {
            active[State::Tag as usize] = active[State::Tag as usize].max(1);
        }
        i += 1;
        // The following one or two bytes might complete a new tag opener.
        if b == b'<' || (b == b'/' && i >= 2 && bytes[i - 2] == b'<') {
            continue;
        }
        // A lone quoted candidate cannot change state until its delimiter.
        // Never skip a raw '<': it starts an independent candidate.
        for (state, delimiter) in [(State::SingleQuoted, b'\''), (State::DoubleQuoted, b'"')] {
            if active[state as usize] != 0 && active.iter().filter(|n| **n != 0).count() == 1 {
                i += bytes[i..]
                    .iter()
                    .position(|&next| next == b'<' || next == delimiter)
                    .unwrap_or(bytes.len() - i);
                break;
            }
        }
    }
    true
}

#[cfg(test)]
mod tests {
    use super::*;

    fn tag(attributes: u16, separator: &str, value: &str) -> String {
        use std::fmt::Write;
        let mut tag = "<div".to_owned();
        for i in 0..attributes {
            write!(tag, "{separator}data-{i}{value}").unwrap();
        }
        tag.push('>');
        tag
    }

    #[test]
    fn counts_attributes_in_tag_syntax_and_html_error_recovery() {
        for (separator, value) in [(" ", ""), ("/", ""), ("\r", "=plain"), ("", "=\"\"")] {
            // A closing quote may start the next attribute without a space.
            let doc = |n| {
                let s = tag(n, separator, value);
                if separator.is_empty() {
                    s.replacen("<div", "<div ", 1)
                } else {
                    s
                }
            };
            assert!(within_budget(&doc(MAX_ATTRIBUTES_PER_TAG)));
            assert!(!within_budget(&doc(MAX_ATTRIBUTES_PER_TAG + 1)));
        }
    }

    #[test]
    fn ignores_delimiters_inside_real_quoted_values() {
        let long_value = " &quot; > / a=b".repeat(1_000);
        let input = format!(r#"<div title="{long_value}" data-x='one > two'>text</div>"#);
        assert!(within_budget(&input));
    }

    #[test]
    fn checks_real_openers_inside_tag_shaped_raw_text() {
        let input = format!(
            "<script>const example = '<x data-v=\"';</script>{}",
            tag(MAX_ATTRIBUTES_PER_TAG + 1, " ", "")
        );
        assert!(!within_budget(&input));
    }

    #[test]
    fn rejects_many_tags_which_each_fit_their_own_limit() {
        let one = tag(128, " ", "");
        let input = one.repeat(MAX_DOCUMENT_ATTRIBUTE_STARTS / 128);
        assert!(within_budget(&input));
        assert!(!within_budget(&(input + "<i id=x>")));
    }
}
