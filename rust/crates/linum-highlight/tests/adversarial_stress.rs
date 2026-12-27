//! Deterministic adversarial, incremental-equivalence fuzz, and large-document stress suite
//! for `linum-highlight`.

#![forbid(unsafe_code)]

use linum_core::{Document, DocumentId};
use linum_highlight::{
    DocumentHighlighter, HighlightSpan, LineEditDelta, LineState, MAX_SPANS_PER_LINE,
    highlight_line, highlight_line_with_state, scan_line_state,
};

struct XorShift64(u64);

impl XorShift64 {
    fn new(seed: u64) -> Self {
        Self(seed)
    }

    fn next_u64(&mut self) -> u64 {
        let mut x = self.0;
        x ^= x >> 12;
        x ^= x << 25;
        x ^= x >> 27;
        self.0 = x;
        x.wrapping_mul(0x2545_F491_4F6C_DD1D)
    }

    fn next_usize(&mut self, bound: usize) -> usize {
        if bound <= 1 {
            return 0;
        }
        usize::try_from(self.next_u64() % (bound as u64)).unwrap_or(0)
    }
}

const LINE_ATOMS: &[&str] = &[
    "# Title ",
    "### Heading ##",
    "```rust",
    "```",
    "~~~~",
    "```inline```",
    "<!-- open",
    "close -->",
    "<!-- both -->",
    "> quote ",
    "- [x] task ",
    "1. ordered ",
    "| A | B |",
    "| :--- | ---: |",
    "---",
    "**bold** ",
    "*em* ",
    "_under_ ",
    "foo_bar_baz ",
    "привет_мир ",
    "~~strike~~ ",
    "`code` ",
    "$x^2$ ",
    "$$",
    "$$a + b$$ ",
    r"\(y'\) ",
    r"\[",
    r"\]",
    r"\[a + b\] ",
    r"\\(esc\) ",
    "$100 ",
    "[label](https://linum.app) ",
    "<https://linum.app> ",
    "<span>",
    "🌿 ",
    "*🌿*",
    "`👨‍👩‍👧‍👦`",
    "👨‍👩‍👧‍👦 ",
    "Кириллица ",
    "",
];

fn assert_spans_valid_utf16(line: &str, spans: &[HighlightSpan]) {
    let trimmed = line.trim_end_matches(['\r', '\n']);
    let units: Vec<u16> = trimmed.encode_utf16().collect();
    let max_utf16 = units.len();
    assert!(spans.len() <= MAX_SPANS_PER_LINE);
    let mut prev_end = 0u32;
    for span in spans {
        let start = span.start_utf16 as usize;
        let end = span.end_utf16 as usize;
        assert!(span.start_utf16 < span.end_utf16);
        assert!(span.start_utf16 >= prev_end);
        assert!(end <= max_utf16);
        if start > 0 && start < max_utf16 {
            let split = (0xD800..=0xDBFF).contains(&units[start - 1])
                && (0xDC00..=0xDFFF).contains(&units[start]);
            assert!(!split, "highlight start splits surrogate pair on {line:?}");
        }
        if end > 0 && end < max_utf16 {
            let split = (0xD800..=0xDBFF).contains(&units[end - 1])
                && (0xDC00..=0xDFFF).contains(&units[end]);
            assert!(!split, "highlight end splits surrogate pair on {line:?}");
        }
        prev_end = span.end_utf16;
    }
}

fn generate_random_doc(rng: &mut XorShift64, line_count: usize) -> String {
    let mut out = String::with_capacity(line_count * 24);
    for idx in 0..line_count {
        if idx > 0 {
            out.push('\n');
        }
        let pieces = rng.next_usize(4);
        for _ in 0..pieces {
            out.push_str(LINE_ATOMS[rng.next_usize(LINE_ATOMS.len())]);
        }
    }
    out
}

#[test]
fn fuzz_state_scanner_equivalence_and_utf16_boundaries() {
    let mut rng = XorShift64::new(0x5A17_9921_ABCD_EF01);
    let states = [
        LineState::Normal,
        LineState::InHtmlComment,
        LineState::InMathBlock,
        LineState::InBracketMathBlock,
        LineState::InCodeFence {
            marker: linum_highlight::FenceMarker::Backtick,
            len: 3,
        },
        LineState::InCodeFence {
            marker: linum_highlight::FenceMarker::Tilde,
            len: 4,
        },
    ];

    for _ in 0..1_500 {
        let pieces = 1 + rng.next_usize(8);
        let mut line = String::new();
        for _ in 0..pieces {
            line.push_str(LINE_ATOMS[rng.next_usize(LINE_ATOMS.len())]);
        }
        for state in states {
            let (spans, exit_hl) = highlight_line_with_state(&line, state);
            let exit_scan = scan_line_state(&line, state);
            assert_eq!(
                exit_hl, exit_scan,
                "state mismatch on {line:?} from {state:?}"
            );
            assert_spans_valid_utf16(&line, &spans);
        }
    }
}

#[test]
fn fuzz_incremental_highlighter_matches_fresh_sync_across_random_edits() {
    let mut rng = XorShift64::new(0x9E37_79B9_7F4A_7C15);

    for trial in 0..120usize {
        let initial_lines = 1 + rng.next_usize(30);
        let initial = generate_random_doc(&mut rng, initial_lines);
        let mut doc = Document::from_text(DocumentId(trial as u64 + 1), &initial);
        let mut incremental = DocumentHighlighter::new();
        incremental.sync(&doc);

        for _ in 0..12 {
            let prev_rev = doc.revision();
            let old_lines = doc.metrics().line_count;
            let text = doc.to_utf8_string();
            let char_offsets: Vec<usize> = {
                let mut v = Vec::new();
                let mut acc = 0usize;
                v.push(0);
                for ch in text.chars() {
                    acc += ch.len_utf16();
                    v.push(acc);
                }
                v
            };

            let a = rng.next_usize(char_offsets.len());
            let b = rng.next_usize(char_offsets.len());
            let start_utf16 = char_offsets[a.min(b)];
            let end_utf16 = char_offsets[a.max(b)];
            let start_line = doc.line_index_for_utf16(start_utf16);
            let inserted_lines = 1 + rng.next_usize(4);
            let inserted = generate_random_doc(&mut rng, inserted_lines);

            let edit_result = doc.edit_utf16(start_utf16, end_utf16, &inserted, false);
            assert!(
                edit_result.is_ok(),
                "valid UTF-16 boundary edit must succeed on trial {trial}: {edit_result:?}"
            );
            if let Ok(outcome) = edit_result {
                let affected_end = doc.line_index_for_utf16(outcome.cursor_utf16);
                incremental.mark_dirty(LineEditDelta {
                    prev_revision: prev_rev,
                    new_revision: outcome.revision,
                    start_line,
                    affected_end_line: affected_end,
                    old_line_count: old_lines,
                    new_line_count: doc.metrics().line_count,
                });
            }

            // Occasionally batch 2 edits before syncing, then assert 100% equivalence with fresh sync.
            if rng.next_usize(2) == 0 {
                let mut fresh = DocumentHighlighter::new();
                let total = doc.metrics().line_count;
                let inc_flat = incremental.highlight_viewport_flat(&doc, 0, total);
                let fresh_flat = fresh.highlight_viewport_flat(&doc, 0, total);
                assert_eq!(inc_flat, fresh_flat, "incremental drift on trial {trial}");
            }
        }

        // Unconditional end-of-trial equivalence check so trailing batched edits are always verified.
        let mut final_fresh = DocumentHighlighter::new();
        let total = doc.metrics().line_count;
        assert_eq!(
            incremental.highlight_viewport_flat(&doc, 0, total),
            final_fresh.highlight_viewport_flat(&doc, 0, total),
            "trailing incremental drift on trial {trial}"
        );
    }
}

#[test]
fn stresses_ten_thousand_line_document_and_fifty_thousand_char_adversarial_line() {
    // 1. 50,000-char pathological single line must complete cleanly with bounded spans.
    let mixed = "[*`_<!--|🌿](https://a.b) ".repeat(2_000);
    let spans = highlight_line(&mixed);
    assert_spans_valid_utf16(&mixed, &spans);

    // 2. 10,000-line document mid-file edit matches fresh highlight identically.
    let mut big = String::with_capacity(10_000 * 32);
    for i in 0..10_000usize {
        if i > 0 {
            big.push('\n');
        }
        if i % 20 == 0 {
            big.push_str("## Section **bold** `code` 🌿");
        } else {
            big.push_str("- [x] Task item with [link](https://linum.app)");
        }
    }
    let mut doc = Document::from_text(DocumentId(99), &big);
    let mut incremental = DocumentHighlighter::new();
    incremental.sync(&doc);

    let prev_rev = doc.revision();
    let old_lines = doc.metrics().line_count;
    // Open an unclosed fence at line 5,000 and verify state propagates all the way to line 9,999.
    let target_line = 5_000usize;
    let mut offset_utf16 = 0usize;
    for line in big.split('\n').take(target_line) {
        offset_utf16 += line.encode_utf16().count() + 1;
    }
    let open_res = doc.edit_utf16(offset_utf16, offset_utf16, "```rust\nlet x = 1;\n", false);
    assert!(open_res.is_ok());
    if let Ok(out) = open_res {
        incremental.mark_dirty(LineEditDelta {
            prev_revision: prev_rev,
            new_revision: out.revision,
            start_line: target_line,
            affected_end_line: doc.line_index_for_utf16(out.cursor_utf16),
            old_line_count: old_lines,
            new_line_count: doc.metrics().line_count,
        });
    }

    let mut fresh_open = DocumentHighlighter::new();
    let tail_line = doc.metrics().line_count - 1;
    assert_eq!(
        incremental.highlight_viewport_flat(&doc, tail_line.saturating_sub(10), 11),
        fresh_open.highlight_viewport_flat(&doc, tail_line.saturating_sub(10), 11)
    );
    assert_eq!(
        incremental.entry_state(tail_line),
        LineState::InCodeFence {
            marker: linum_highlight::FenceMarker::Backtick,
            len: 3,
        }
    );

    // Close the fence at line 5,002 and verify state converges back to Normal through line 9,999.
    let close_offset = offset_utf16 + "```rust\nlet x = 1;\n".encode_utf16().count();
    let rev_before_close = doc.revision();
    let lines_before_close = doc.metrics().line_count;
    let close_res = doc.edit_utf16(close_offset, close_offset, "```\n", false);
    assert!(close_res.is_ok());
    if let Ok(out) = close_res {
        incremental.mark_dirty(LineEditDelta {
            prev_revision: rev_before_close,
            new_revision: out.revision,
            start_line: target_line + 2,
            affected_end_line: doc.line_index_for_utf16(out.cursor_utf16),
            old_line_count: lines_before_close,
            new_line_count: doc.metrics().line_count,
        });
    }

    let mut fresh_closed = DocumentHighlighter::new();
    let closed_tail = doc.metrics().line_count - 1;
    assert_eq!(
        incremental.highlight_viewport_flat(&doc, closed_tail.saturating_sub(10), 11),
        fresh_closed.highlight_viewport_flat(&doc, closed_tail.saturating_sub(10), 11)
    );
    assert_eq!(incremental.entry_state(closed_tail), LineState::Normal);
}

#[test]
#[ignore = "manual release throughput benchmark; run with cargo test --release -- --ignored --nocapture"]
#[allow(clippy::print_stdout)]
fn bench_highlighter_viewport_throughput() {
    use std::time::Instant;

    let mut big = String::with_capacity(10_000 * 48);
    for i in 0..10_000usize {
        if i > 0 {
            big.push('\n');
        }
        if i % 20 == 0 {
            big.push_str("## Section **bold** `code` 🌿");
        } else {
            big.push_str("- [x] Task item with [link](https://linum.app)");
        }
    }
    let mut doc = Document::from_text(DocumentId(100), &big);
    let mut hl = DocumentHighlighter::new();

    let t_sync = Instant::now();
    hl.sync(&doc);
    let sync_us = t_sync.elapsed().as_micros();

    let t_vp = Instant::now();
    let vp_flat = hl.highlight_viewport_flat(&doc, 5_000, 60);
    let viewport_us = t_vp.elapsed().as_micros();

    let prev_rev = doc.revision();
    let old_lines = doc.metrics().line_count;
    let t_edit = Instant::now();
    if let Ok(out) = doc.edit_utf16(100_000, 100_000, "**live** ", false) {
        let start_line = doc.line_index_for_utf16(100_000);
        hl.mark_dirty(LineEditDelta {
            prev_revision: prev_rev,
            new_revision: out.revision,
            start_line,
            affected_end_line: doc.line_index_for_utf16(out.cursor_utf16),
            old_line_count: old_lines,
            new_line_count: doc.metrics().line_count,
        });
        let _ = hl.highlight_viewport_flat(&doc, start_line.saturating_sub(5), 60);
    }
    let incremental_edit_and_vp_us = t_edit.elapsed().as_micros();

    println!(
        "BENCH_HIGHLIGHT lines={} sync_us={} viewport_60_us={} viewport_ints={} edit_plus_vp_us={}",
        doc.metrics().line_count,
        sync_us,
        viewport_us,
        vp_flat.len(),
        incremental_edit_and_vp_us
    );
}
