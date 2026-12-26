//! Deterministic adversarial, fuzz, binary-codec, and large-document stress suite for
//! `linum-parser`.

#![forbid(unsafe_code)]

use std::fmt::Write as _;

use linum_core::{Document, DocumentId};
use linum_parser::{
    BlockKind, CodecError, InlineSpan, MAX_DECODE_BLOCKS, MAX_DECODE_SPANS, MAX_DECODE_TABLE_CELLS,
    RenderBlock, WIRE_MAGIC, WIRE_VERSION, decode_blocks, encode_blocks, extract_toc,
    find_block_for_line, parse_blocks, parse_document,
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

const GRAMMAR_ATOMS: &[&str] = &[
    "# ",
    "## ",
    "###### ",
    "> ",
    "> > ",
    "- ",
    "* ",
    "+ ",
    "1. ",
    "42) ",
    "- [ ] ",
    "- [x] ",
    "- [X] ",
    "```rust\n",
    "```\n",
    "~~~\n",
    "---",
    "***",
    "___",
    "**",
    "*",
    "__",
    "_",
    "~~",
    "`",
    "``",
    "$x^2$",
    "$$\\frac{a}{b}$$",
    "\n$$\n\\sum_{i=1}^n i\n$$\n",
    "$100 ",
    "[",
    "](",
    "![",
    "](https://linum.app/a(b)?x=1#s)",
    "](javascript:alert(1))",
    "](mailto:dev@linum.app)",
    ")",
    "| ",
    " | ",
    "\n| :--- | :---: | ---: |\n",
    "<!--",
    "-->",
    "<br>",
    "<span>",
    "</span>",
    "<https://example.com>",
    "  \n",
    "\\\n",
    "\r\n",
    "\n",
    "\n\n",
    " ",
    "\t",
    "word",
    "Лён",
    "Привет_мир",
    "中文",
    "e\u{0301}",
    "🌿",
    "👨‍👩‍👧‍👦",
    "\u{2028}",
    "\u{0000}",
    "\u{0007}",
];

fn assert_valid_utf16_spans(text: &str, spans: &[InlineSpan]) {
    let units: Vec<u16> = text.encode_utf16().collect();
    let max_utf16 = units.len();
    for span in spans {
        let start = span.start_utf16 as usize;
        let end = span.end_utf16 as usize;
        assert!(start < end, "span must be non-empty: {span:?}");
        assert!(
            end <= max_utf16,
            "span {span:?} exceeds UTF-16 length {max_utf16} for {text:?}"
        );
        // Must never split a UTF-16 surrogate pair (`0xD800..=0xDBFF` followed by `0xDC00..=0xDFFF`).
        if start > 0 && start < max_utf16 {
            let is_split = (0xD800..=0xDBFF).contains(&units[start - 1])
                && (0xDC00..=0xDFFF).contains(&units[start]);
            assert!(!is_split, "span start splits surrogate pair: {span:?}");
        }
        if end > 0 && end < max_utf16 {
            let is_split = (0xD800..=0xDBFF).contains(&units[end - 1])
                && (0xDC00..=0xDFFF).contains(&units[end]);
            assert!(!is_split, "span end splits surrogate pair: {span:?}");
        }
    }
}

fn assert_blocks_invariants(source: &str, blocks: &[RenderBlock]) {
    let doc = Document::from_text(DocumentId(1), source);
    let total_lines = doc.metrics().line_count.max(1);
    let mut prev_start = 0usize;

    for (idx, block) in blocks.iter().enumerate() {
        assert!(
            block.start_line <= block.end_line,
            "block {idx} start_line {} > end_line {}",
            block.start_line,
            block.end_line
        );
        assert!(
            block.end_line < total_lines,
            "block {idx} end_line {} >= total_lines {total_lines}",
            block.end_line
        );
        if idx > 0 {
            assert!(
                block.start_line >= prev_start,
                "blocks must be non-decreasing by start_line: prev={prev_start}, curr={}",
                block.start_line
            );
        }
        prev_start = block.start_line;
        assert_valid_utf16_spans(&block.text, &block.spans);

        match &block.kind {
            BlockKind::Heading { level } => assert!((1..=6).contains(level)),
            BlockKind::BlockQuote { depth } => assert!(*depth >= 1),
            BlockKind::Table {
                alignments,
                column_count,
                row_count,
                cells,
            } => {
                let cols = usize::from(*column_count);
                let rows = usize::from(*row_count);
                assert_eq!(alignments.len(), cols);
                assert_eq!(cells.len(), cols.saturating_mul(rows));
                assert!(cells.len() <= MAX_DECODE_TABLE_CELLS);
                for cell in cells {
                    assert_valid_utf16_spans(&cell.text, &cell.spans);
                }
            }
            BlockKind::Paragraph
            | BlockKind::CodeBlock { .. }
            | BlockKind::ListItem { .. }
            | BlockKind::ThematicBreak
            | BlockKind::MathBlock { .. } => {}
        }
    }

    // TOC and binary line search invariants.
    let toc = extract_toc(blocks);
    for entry in &toc {
        assert!(entry.block_index < blocks.len());
        assert!(find_block_for_line(blocks, entry.start_line).is_some());
    }

    // Wire codec round-trip must be lossless for every parsed block stream.
    let encoded = encode_blocks(blocks);
    assert!(encoded.is_ok(), "encode_blocks failed: {encoded:?}");
    if let Ok(bytes) = encoded {
        let decoded = decode_blocks(&bytes);
        assert!(decoded.is_ok(), "decode_blocks failed: {decoded:?}");
        if let Ok(roundtripped) = decoded {
            assert_eq!(roundtripped, blocks);
        }
    }
}

#[test]
fn fuzz_parser_and_wire_codec_across_two_thousand_adversarial_documents() {
    let mut rng = XorShift64::new(0x4C49_4E55_4D5F_4D44);
    for case in 0..2_000usize {
        let token_count = 1 + rng.next_usize(96);
        let mut md = String::with_capacity(token_count * 8);
        for _ in 0..token_count {
            let atom = GRAMMAR_ATOMS[rng.next_usize(GRAMMAR_ATOMS.len())];
            md.push_str(atom);
        }
        let blocks = parse_blocks(&md);
        assert_blocks_invariants(&md, &blocks);

        // Spot-check parse_document equivalence on every 10th document.
        if case % 10 == 0 {
            let doc = Document::from_text(DocumentId(7), &md);
            assert_eq!(parse_document(&doc), blocks);
        }
    }
}

#[test]
fn fuzz_binary_decoder_never_panics_on_corrupted_truncated_or_random_payloads() {
    let sample = "# Title 🌿\n\n**Bold** [link](https://linum.app)\n\n| A | B |\n|---|---|\n| 1 | 2 |\n\n```rs\nfn x(){}\n```\n";
    let valid_blocks = parse_blocks(sample);
    let valid_bytes = match encode_blocks(&valid_blocks) {
        Ok(b) => b,
        Err(err) => {
            assert_eq!(format!("{err}"), "");
            return;
        }
    };

    // 1. Every strict prefix truncation must cleanly return Err.
    for cut in 0..valid_bytes.len() {
        assert!(
            decode_blocks(&valid_bytes[..cut]).is_err(),
            "truncation at {cut} must fail cleanly"
        );
    }

    // 2. Single-byte mutations and random binary payloads never panic.
    let mut rng = XorShift64::new(0xC0DE_CAFE_1234_5678);
    for _ in 0..1_500 {
        let mut mutated = valid_bytes.clone();
        let flips = 1 + rng.next_usize(4);
        for _ in 0..flips {
            let pos = rng.next_usize(mutated.len());
            let mask = u8::try_from(1 + rng.next_usize(255)).unwrap_or(1);
            mutated[pos] ^= mask;
        }
        if let Ok(decoded) = decode_blocks(&mutated) {
            assert!(
                encode_blocks(&decoded).is_ok(),
                "any accepted mutated wire payload must satisfy encode invariants"
            );
        }
    }

    for _ in 0..1_000 {
        let len = rng.next_usize(256);
        let mut payload = vec![0u8; len];
        for byte in &mut payload {
            *byte = u8::try_from(rng.next_usize(256)).unwrap_or(0);
        }
        // Inject valid magic/version on half of random inputs to reach deep decoder branches.
        if len >= 8 && rng.next_usize(2) == 0 {
            payload[0..4].copy_from_slice(&WIRE_MAGIC);
            payload[4..6].copy_from_slice(&WIRE_VERSION.to_le_bytes());
            payload[6..8].copy_from_slice(&0u16.to_le_bytes());
        }
        if let Ok(decoded) = decode_blocks(&payload) {
            assert!(
                encode_blocks(&decoded).is_ok(),
                "any accepted random wire payload must satisfy encode invariants"
            );
        }
    }

    // 3. Targeted OOM-attack frames exercising every codec safety cap and asserting exact errors.
    assert_targeted_codec_oom_caps();
}

fn assert_targeted_codec_oom_caps() {
    let push_header = |buf: &mut Vec<u8>, block_count: u32| {
        buf.extend_from_slice(&WIRE_MAGIC);
        buf.extend_from_slice(&WIRE_VERSION.to_le_bytes());
        buf.extend_from_slice(&0u16.to_le_bytes());
        buf.extend_from_slice(&block_count.to_le_bytes());
    };

    // block_count > MAX_DECODE_BLOCKS
    let mut bad_blocks = Vec::new();
    push_header(
        &mut bad_blocks,
        u32::try_from(MAX_DECODE_BLOCKS + 1).unwrap_or(u32::MAX),
    );
    assert!(matches!(
        decode_blocks(&bad_blocks),
        Err(CodecError::LimitExceeded(_))
    ));

    // span_count > MAX_DECODE_SPANS inside a Paragraph block
    let mut bad_spans = Vec::new();
    push_header(&mut bad_spans, 1);
    bad_spans.push(2u8); // KIND_PARAGRAPH
    bad_spans.extend_from_slice(&0u32.to_le_bytes()); // start_line
    bad_spans.extend_from_slice(&0u32.to_le_bytes()); // end_line
    bad_spans.extend_from_slice(&0u32.to_le_bytes()); // text_len = 0
    bad_spans.extend_from_slice(
        &u32::try_from(MAX_DECODE_SPANS + 1)
            .unwrap_or(u32::MAX)
            .to_le_bytes(),
    );
    assert!(matches!(
        decode_blocks(&bad_spans),
        Err(CodecError::LimitExceeded(_))
    ));

    // cell_count > MAX_DECODE_TABLE_CELLS inside a Table block
    let mut bad_table = Vec::new();
    push_header(&mut bad_table, 1);
    bad_table.push(7u8); // KIND_TABLE
    bad_table.extend_from_slice(&0u32.to_le_bytes()); // start_line
    bad_table.extend_from_slice(&0u32.to_le_bytes()); // end_line
    let cols = 1_000u16;
    let rows = u16::try_from(MAX_DECODE_TABLE_CELLS / 1_000 + 1).unwrap_or(u16::MAX);
    bad_table.extend_from_slice(&cols.to_le_bytes());
    bad_table.extend_from_slice(&rows.to_le_bytes());
    bad_table.resize(bad_table.len() + usize::from(cols), 0u8); // alignments
    bad_table.extend_from_slice(
        &u32::try_from(MAX_DECODE_TABLE_CELLS + 1)
            .unwrap_or(u32::MAX)
            .to_le_bytes(),
    );
    assert!(matches!(
        decode_blocks(&bad_table),
        Err(CodecError::LimitExceeded(_))
    ));

    // string byte length exceeding JVM i32::MAX -> IntegerOverflow
    let mut bad_str = Vec::new();
    push_header(&mut bad_str, 1);
    bad_str.push(2u8); // KIND_PARAGRAPH
    bad_str.extend_from_slice(&0u32.to_le_bytes());
    bad_str.extend_from_slice(&0u32.to_le_bytes());
    bad_str.extend_from_slice(&u32::MAX.to_le_bytes());
    assert!(matches!(
        decode_blocks(&bad_str),
        Err(CodecError::IntegerOverflow(_))
    ));
}

#[test]
fn handles_pathological_nesting_emphasis_backticks_and_oversized_tables() {
    // 500-deep nested blockquote (tests depth saturation to u8::MAX & stack safety).
    let deep_quote = format!("{}leaf text\n", "> ".repeat(500));
    let quote_blocks = parse_blocks(&deep_quote);
    assert_blocks_invariants(&deep_quote, &quote_blocks);
    assert!(quote_blocks.iter().any(|b| matches!(
        b.kind,
        BlockKind::BlockQuote { depth } if depth == u8::MAX
    )));

    // 200-deep nested list.
    let mut deep_list = String::new();
    for depth in 0..200usize {
        for _ in 0..depth {
            deep_list.push_str("  ");
        }
        deep_list.push_str("- item\n");
    }
    let list_blocks = parse_blocks(&deep_list);
    assert_blocks_invariants(&deep_list, &list_blocks);

    // Pathological unmatched emphasis, brackets, and backticks (guards against quadratic blowup).
    let emphasis_bomb = "*a ".repeat(25_000);
    assert_blocks_invariants(&emphasis_bomb, &parse_blocks(&emphasis_bomb));

    let bracket_bomb = format!("{}{}", "[".repeat(20_000), "](".repeat(20_000));
    assert_blocks_invariants(&bracket_bomb, &parse_blocks(&bracket_bomb));

    let backtick_bomb = "`".repeat(10_000);
    assert_blocks_invariants(&backtick_bomb, &parse_blocks(&backtick_bomb));

    // Oversized GFM table exceeding MAX_DECODE_TABLE_CELLS (200 cols x 600 rows = 120,000 cells).
    let cols = 200usize;
    let rows = 600usize;
    let mut big_table = String::with_capacity(cols * rows * 4);
    for c in 0..cols {
        let _ = write!(big_table, "|H{c}");
    }
    big_table.push_str("|\n");
    for _ in 0..cols {
        big_table.push_str("|---");
    }
    big_table.push_str("|\n");
    for r in 0..rows {
        for c in 0..cols {
            let _ = write!(big_table, "|{r}:{c}");
        }
        big_table.push_str("|\n");
    }
    let table_blocks = parse_blocks(&big_table);
    assert_blocks_invariants(&big_table, &table_blocks);
    assert!(table_blocks.iter().any(|b| matches!(
        &b.kind,
        BlockKind::Table { cells, .. } if cells.len() <= MAX_DECODE_TABLE_CELLS
    )));
}

#[test]
fn parses_and_roundtrips_two_megabyte_realistic_markdown_document() {
    let section = "## Раздел документа 🌿\n\n\
        Обычный абзац с **жирным**, *курсивом*, ~~зачёркнутым~~, `inline_code()` и \
        [ссылкой](https://linum.app/docs).\n\n\
        > Цитата с проверкой UTF-16 смещений и эмодзи 🚀.\n\n\
        - [x] Реализовать парсер\n\
        - [ ] Проверить экспорт PDF\n\n\
        ```rust\n\
        fn main() { let x = 42; }\n\
        ```\n\n\
        | Ключ | Значение | Статус |\n\
        | :--- | :---: | ---: |\n\
        | Linum | Offline | OK |\n\n";

    let target_bytes = 2 * 1024 * 1024;
    let repeats = target_bytes / section.len() + 1;
    let mut doc_text = String::with_capacity(repeats * section.len());
    for _ in 0..repeats {
        doc_text.push_str(section);
    }
    assert!(doc_text.len() >= target_bytes);

    let blocks = parse_blocks(&doc_text);
    assert!(blocks.len() > 1_000);
    let encoded = encode_blocks(&blocks);
    assert!(encoded.is_ok());
    if let Ok(bytes) = encoded {
        let decoded = decode_blocks(&bytes);
        assert!(decoded.is_ok());
        if let Ok(roundtripped) = decoded {
            assert_eq!(roundtripped, blocks);
        }
    }
}

#[test]
#[ignore = "manual release throughput benchmark; run with cargo test --release -- --ignored --nocapture"]
#[allow(clippy::print_stdout)]
fn bench_parser_and_codec_throughput() {
    use std::time::Instant;

    let section = "## Section Heading 🌿\n\n\
        Paragraph with **bold**, *italic*, ~~strike~~, `inline_code()`, and \
        [link](https://linum.app/docs).\n\n\
        > Quoted text with Cyrillic Привет and UTF-16 emoji 🚀.\n\n\
        - [x] Completed task\n\
        - [ ] Open task\n\n\
        ```rust\n\
        fn main() { let x = 42; }\n\
        ```\n\n\
        | Key | Value | Status |\n\
        | :--- | :---: | ---: |\n\
        | Linum | Offline | OK |\n\n";

    let target_bytes = 1024 * 1024;
    let repeats = target_bytes / section.len() + 1;
    let mut one_mb = String::with_capacity(repeats * section.len());
    for _ in 0..repeats {
        one_mb.push_str(section);
    }

    let t_open = Instant::now();
    let doc = Document::from_text(DocumentId(1), &one_mb);
    let open_us = t_open.elapsed().as_micros();

    let t_parse = Instant::now();
    let blocks = parse_blocks(&one_mb);
    let parse_us = t_parse.elapsed().as_micros();

    let t_encode = Instant::now();
    let wire = encode_blocks(&blocks).unwrap_or_default();
    let encode_us = t_encode.elapsed().as_micros();

    let t_decode = Instant::now();
    let decoded = decode_blocks(&wire).unwrap_or_default();
    let decode_us = t_decode.elapsed().as_micros();

    let t_search = Instant::now();
    let matches = linum_core::search_document(
        &doc,
        "Offline",
        linum_core::SearchOptions {
            case_sensitive: false,
            whole_word: false,
            max_matches: 10_000,
        },
    );
    let search_us = t_search.elapsed().as_micros();

    println!(
        "BENCH_PARSER bytes={} lines={} blocks={} wire_bytes={} open_us={} parse_us={} encode_us={} decode_us={} search_matches={} search_us={}",
        one_mb.len(),
        doc.metrics().line_count,
        decoded.len(),
        wire.len(),
        open_us,
        parse_us,
        encode_us,
        decode_us,
        matches.len(),
        search_us
    );
}
