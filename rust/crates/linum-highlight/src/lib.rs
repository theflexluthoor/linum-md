//! Linear-time incremental Markdown + GFM syntax tokenizer producing compact UTF-16 span
//! arrays suitable for low-allocation JNI transfer (`IntArray` flat triples and viewport batches).

#![forbid(unsafe_code)]

mod incremental;
mod inline;
mod lexer;
mod model;

pub use incremental::{DocumentHighlighter, LineEditDelta};
pub use lexer::{highlight_line, highlight_line_with_state, scan_line_state};
pub use model::{
    FenceMarker, HighlightSpan, LineState, MAX_SPANS_PER_LINE, TokenKind, encode_flat_spans,
    encode_viewport_spans,
};

#[cfg(test)]
mod tests {
    use linum_core::{Document, DocumentId};

    use super::*;

    fn assert_strictly_ascending_non_overlapping(line: &str, spans: &[HighlightSpan]) {
        let max_utf16 = line.trim_end_matches(['\r', '\n']).encode_utf16().count();
        let mut prev_end = 0u32;
        for span in spans {
            assert!(span.start_utf16 < span.end_utf16);
            assert!(span.start_utf16 >= prev_end);
            assert!((span.end_utf16 as usize) <= max_utf16);
            prev_end = span.end_utf16;
        }
    }

    #[test]
    fn highlights_heading_with_cyrillic_and_emoji_in_utf16() {
        let line = "## 🌿 Лён\n";
        let spans = highlight_line(line);
        assert_strictly_ascending_non_overlapping(line, &spans);
        assert_eq!(
            spans,
            vec![
                HighlightSpan {
                    start_utf16: 0,
                    end_utf16: 2,
                    kind: TokenKind::HeadingMarker,
                },
                HighlightSpan {
                    start_utf16: 3,
                    end_utf16: 9,
                    kind: TokenKind::HeadingText,
                },
            ]
        );
    }

    #[test]
    fn encodes_flat_span_triples() {
        let spans = highlight_line("- item `code`");
        let flat = encode_flat_spans(&spans);
        assert_eq!(flat, vec![0, 1, 6, 7, 13, 4]);
    }

    #[test]
    fn inline_code_spans_track_utf16_after_emoji_in_linear_pass() {
        let line = "🌿 `a` и `б`";
        let spans = highlight_line(line);
        assert_strictly_ascending_non_overlapping(line, &spans);
        assert_eq!(
            spans,
            vec![
                HighlightSpan {
                    start_utf16: 3,
                    end_utf16: 6,
                    kind: TokenKind::InlineCode,
                },
                HighlightSpan {
                    start_utf16: 9,
                    end_utf16: 12,
                    kind: TokenKind::InlineCode,
                },
            ]
        );
    }

    #[test]
    fn highlights_rich_markdown_and_protects_ascii_and_cyrillic_intraword_underscores() {
        let line =
            "**bold** *it* ~~old~~ [Linum](https://linum.app) foo_bar_baz привет_мир_лён _курс_";
        let spans = highlight_line(line);
        assert_strictly_ascending_non_overlapping(line, &spans);
        assert!(spans.contains(&HighlightSpan {
            start_utf16: 2,
            end_utf16: 6,
            kind: TokenKind::Strong,
        }));
        assert!(spans.contains(&HighlightSpan {
            start_utf16: 10,
            end_utf16: 12,
            kind: TokenKind::Emphasis,
        }));
        assert!(spans.contains(&HighlightSpan {
            start_utf16: 16,
            end_utf16: 19,
            kind: TokenKind::Strikethrough,
        }));
        assert!(spans.contains(&HighlightSpan {
            start_utf16: 23,
            end_utf16: 28,
            kind: TokenKind::LinkText,
        }));
        assert!(spans.contains(&HighlightSpan {
            start_utf16: 30,
            end_utf16: 47,
            kind: TokenKind::LinkUrl,
        }));
        // Neither `foo_bar_baz` nor Cyrillic `привет_мир_лён` produces Emphasis; `_курс_` does.
        let emphasis_count = spans
            .iter()
            .filter(|s| s.kind == TokenKind::Emphasis)
            .count();
        assert_eq!(emphasis_count, 2); // `*it*` and `_курс_` only
    }

    #[test]
    fn preserves_characters_immediately_after_html_tags_and_autolinks() {
        let html_em = "<b>*hi*</b>";
        let spans = highlight_line(html_em);
        assert_strictly_ascending_non_overlapping(html_em, &spans);
        assert!(spans.contains(&HighlightSpan {
            start_utf16: 0,
            end_utf16: 3,
            kind: TokenKind::HtmlTag,
        }));
        assert!(spans.contains(&HighlightSpan {
            start_utf16: 4,
            end_utf16: 6,
            kind: TokenKind::Emphasis,
        }));
        assert!(spans.contains(&HighlightSpan {
            start_utf16: 7,
            end_utf16: 11,
            kind: TokenKind::HtmlTag,
        }));

        let adj_tags = "<span><div>";
        let tag_spans = highlight_line(adj_tags);
        assert_eq!(tag_spans.len(), 2);
        assert_eq!(tag_spans[0].start_utf16, 0);
        assert_eq!(tag_spans[1].start_utf16, 6);

        let autolink_bold = "<https://linum.app>**bold**";
        let ab_spans = highlight_line(autolink_bold);
        assert_strictly_ascending_non_overlapping(autolink_bold, &ab_spans);
        assert!(ab_spans.iter().any(|s| s.kind == TokenKind::LinkUrl));
        assert!(ab_spans.iter().any(|s| s.kind == TokenKind::Strong));
    }

    #[test]
    fn handles_nested_quotes_tasks_rules_tables_and_rejects_list_pipe_false_positive() {
        let quote_task = "> > 12. [x] Check <dev@linum.app>";
        let spans = highlight_line(quote_task);
        assert_strictly_ascending_non_overlapping(quote_task, &spans);
        assert_eq!(spans[0].kind, TokenKind::BlockQuoteMarker);
        assert_eq!(spans[1].kind, TokenKind::BlockQuoteMarker);
        assert_eq!(spans[2].kind, TokenKind::ListMarker);
        assert_eq!(spans[3].kind, TokenKind::TaskMarker);
        assert!(spans.iter().any(|s| s.kind == TokenKind::LinkUrl));

        assert_eq!(
            highlight_line("- - -"),
            vec![HighlightSpan {
                start_utf16: 0,
                end_utf16: 5,
                kind: TokenKind::ThematicBreak,
            }]
        );
        assert_eq!(
            highlight_line("| :--- | ---: |"),
            vec![HighlightSpan {
                start_utf16: 0,
                end_utf16: 15,
                kind: TokenKind::TableDelimiter,
            }]
        );
        // Unordered list item containing `|` must stay a ListMarker, not a table separator row.
        assert_eq!(
            highlight_line("- |"),
            vec![HighlightSpan {
                start_utf16: 0,
                end_utf16: 1,
                kind: TokenKind::ListMarker,
            }]
        );

        let row = "| **A** | `B` |";
        let row_spans = highlight_line(row);
        assert_strictly_ascending_non_overlapping(row, &row_spans);
        assert_eq!(
            row_spans
                .iter()
                .filter(|s| s.kind == TokenKind::TableDelimiter)
                .count(),
            3
        );
    }

    #[test]
    fn scan_line_state_matches_highlight_line_with_state_across_edge_cases() {
        let cases = [
            "",
            "Plain text",
            "```rust",
            "```inline```",
            "````",
            "~~~",
            "<!-- open comment",
            "<!-- closed --> text",
            "<span><!-- open after tag",
            "<https://a.b><!-- open after autolink",
            "**bold <!-- inside bold**",
            "[link](https://a.b/<!--)",
            "`<!-- inside code`",
            "# <!-- heading open ##",
            "end --> **after**",
            "end --> <!-- reopened",
            "end --> **<!-- bold**",
        ];
        let states = [
            LineState::Normal,
            LineState::InCodeFence {
                marker: FenceMarker::Backtick,
                len: 3,
            },
            LineState::InCodeFence {
                marker: FenceMarker::Backtick,
                len: 4,
            },
            LineState::InHtmlComment,
        ];

        for state in states {
            for line in cases {
                let (spans, hl_exit) = highlight_line_with_state(line, state);
                let fast_exit = scan_line_state(line, state);
                assert_eq!(
                    fast_exit, hl_exit,
                    "state mismatch on {line:?} from {state:?}"
                );
                assert_strictly_ascending_non_overlapping(line, &spans);
            }
        }

        // Heading with unclosed `<!--` before `##` must NOT emit HeadingMarker on `##`.
        let (h_spans, h_state) = highlight_line_with_state("# <!-- ##", LineState::Normal);
        assert_eq!(h_state, LineState::InHtmlComment);
        assert_eq!(
            h_spans
                .iter()
                .filter(|s| s.kind == TokenKind::HeadingMarker)
                .count(),
            1
        );
    }

    #[test]
    fn incremental_mark_dirty_handles_multiline_replace_shifted_ranges_and_out_of_order_edits() {
        // 1. Multi-line replacement where new_line_count <= old_line_count (C7).
        let mut doc = Document::from_text(DocumentId(1), "a\nb\nc\n# heading\n");
        let mut hl = DocumentHighlighter::new();
        hl.sync(&doc);
        assert_eq!(hl.entry_state(3), LineState::Normal);

        let prev_rev = doc.revision();
        let old_lines = doc.metrics().line_count;
        // Replace lines 1..=2 ("b\nc") with 2 lines ("x\n```rust"): line count stays 5!
        let outcome = doc.edit_utf16(2, 5, "x\n```rust", false).ok();
        assert!(outcome.is_some());
        if let Some(out) = outcome {
            let dirty_end = doc.line_index_for_utf16(out.cursor_utf16);
            hl.mark_dirty(LineEditDelta {
                prev_revision: prev_rev,
                new_revision: out.revision,
                start_line: 1,
                affected_end_line: dirty_end,
                old_line_count: old_lines,
                new_line_count: doc.metrics().line_count,
            });
        }
        let line3 = hl.highlight_line_at(&doc, 3);
        assert!(line3.is_ok());
        if let Ok(spans) = line3 {
            assert_eq!(spans[0].kind, TokenKind::CodeBlockContent);
        }

        // 2. Two un-synced edits where Edit 2 inserts lines BEFORE Edit 1's dirty line (C8).
        let mut doc2 = Document::from_text(DocumentId(2), "0\n1\n2\n3\n4\n5\n6\n7\n8\n# tail\n");
        let mut hl2 = DocumentHighlighter::new();
        hl2.sync(&doc2);

        // Edit 1 on line 8: change "8" -> "```"
        let r0 = doc2.revision();
        let l0 = doc2.metrics().line_count;
        let off8 = "0\n1\n2\n3\n4\n5\n6\n7\n".encode_utf16().count();
        let e1 = doc2.edit_utf16(off8, off8 + 1, "```", false).ok();
        if let Some(out1) = e1 {
            hl2.mark_dirty(LineEditDelta {
                prev_revision: r0,
                new_revision: out1.revision,
                start_line: 8,
                affected_end_line: doc2.line_index_for_utf16(out1.cursor_utf16),
                old_line_count: l0,
                new_line_count: doc2.metrics().line_count,
            });
        }
        // Edit 2 BEFORE sync: insert 3 new lines at line 1 (shifting line 8 -> line 11, "# tail" -> line 12!)
        let r1 = doc2.revision();
        let l1 = doc2.metrics().line_count;
        let e2 = doc2.edit_utf16(2, 2, "a\nb\nc\n", false).ok();
        if let Some(out2) = e2 {
            hl2.mark_dirty(LineEditDelta {
                prev_revision: r1,
                new_revision: out2.revision,
                start_line: 1,
                affected_end_line: doc2.line_index_for_utf16(out2.cursor_utf16),
                old_line_count: l1,
                new_line_count: doc2.metrics().line_count,
            });
        }
        let tail_spans = hl2.highlight_line_at(&doc2, 12);
        assert!(tail_spans.is_ok());
        if let Ok(spans) = tail_spans {
            assert_eq!(spans[0].kind, TokenKind::CodeBlockContent);
        }

        // 3. Out-of-order concurrent mark_dirty must safely fall back to full sync (C9).
        let mut doc3 = Document::from_text(DocumentId(3), "a\nb\n# c\n");
        let mut hl3 = DocumentHighlighter::new();
        hl3.sync(&doc3);
        let _ = doc3.edit_utf16(0, 1, "```", false); // rev 0 -> 1 (not notified yet)
        let _ = doc3.edit_utf16(4, 5, "x", false); // rev 1 -> 2
        // Notify rev 1 -> 2 out of order (skipping 0 -> 1).
        hl3.mark_dirty(LineEditDelta {
            prev_revision: 1,
            new_revision: 2,
            start_line: 1,
            affected_end_line: 1,
            old_line_count: 4,
            new_line_count: 4,
        });
        let c_spans = hl3.highlight_line_at(&doc3, 2);
        assert!(c_spans.is_ok());
        if let Ok(spans) = c_spans {
            assert_eq!(spans[0].kind, TokenKind::CodeBlockContent);
        }
    }

    #[test]
    fn handles_utf8_tag_boundary_deep_comments_and_adversarial_quadratic_inputs() {
        // C1: Multi-byte Cyrillic character straddling byte offset 256 in `<a ...`.
        let cyrillic_tag = format!("<a {}>", "л".repeat(130));
        let s1 = highlight_line(&cyrillic_tag);
        assert_strictly_ascending_non_overlapping(&cyrillic_tag, &s1);

        // C2: 9,362 consecutive HTML comments must not stack-overflow (iterative).
        let deep_comments = "<!---->".repeat(9_362);
        let s2 = highlight_line(&deep_comments);
        assert_strictly_ascending_non_overlapping(&deep_comments, &s2);

        // C4 & C5 & I1: Unclosed links, image links, autolinks, and long backtick runs stay O(n).
        let evil_links = "[a](".repeat(16_384);
        assert_strictly_ascending_non_overlapping(&evil_links, &highlight_line(&evil_links));

        let evil_imgs = "![](".repeat(16_384);
        assert_strictly_ascending_non_overlapping(&evil_imgs, &highlight_line(&evil_imgs));

        let evil_nested_parens = format!("{})", "[a]((".repeat(13_100));
        assert_strictly_ascending_non_overlapping(
            &evil_nested_parens,
            &highlight_line(&evil_nested_parens),
        );

        let evil_angles = "<".repeat(65_536);
        assert_strictly_ascending_non_overlapping(&evil_angles, &highlight_line(&evil_angles));

        let evil_backticks = format!("* {}", "`".repeat(20).repeat(500));
        assert_strictly_ascending_non_overlapping(
            &evil_backticks,
            &highlight_line(&evil_backticks),
        );
    }

    #[test]
    fn encodes_viewport_batch_flat_layout_and_enforces_streaming_cap() {
        let doc = Document::from_text(DocumentId(2), "# Linum\nPlain\n- a");
        let mut hl = DocumentHighlighter::new();
        let flat = hl.highlight_viewport_flat(&doc, 0, 3);
        assert_eq!(flat, vec![3, 2, 0, 1, 1, 2, 7, 2, 0, 1, 0, 1, 6]);

        // Bounded streaming cap rejects payload before allocating past limit.
        assert_eq!(hl.highlight_viewport_flat_bounded(&doc, 0, 3, 5), None);
        assert_eq!(
            hl.highlight_viewport_flat_bounded(&doc, 0, 3, 13),
            Some(vec![3, 2, 0, 1, 1, 2, 7, 2, 0, 1, 0, 1, 6])
        );
    }

    #[test]
    fn backtick_line_with_backtick_in_info_string_is_inline_code_not_fence() {
        let line = "```inline```";
        let (spans, state) = highlight_line_with_state(line, LineState::Normal);
        assert_eq!(state, LineState::Normal);
        assert_eq!(
            spans,
            vec![HighlightSpan {
                start_utf16: 0,
                end_utf16: 12,
                kind: TokenKind::InlineCode,
            }]
        );
    }

    #[test]
    fn highlights_inline_and_multiline_latex_math_without_false_currency_matches() {
        let inline = "Energy $E = mc^2$ costs $5 and $10.";
        let spans = highlight_line(inline);
        assert_strictly_ascending_non_overlapping(inline, &spans);
        assert_eq!(
            spans,
            vec![
                HighlightSpan {
                    start_utf16: 7,
                    end_utf16: 8,
                    kind: TokenKind::MathDelimiter,
                },
                HighlightSpan {
                    start_utf16: 8,
                    end_utf16: 16,
                    kind: TokenKind::MathContent,
                },
                HighlightSpan {
                    start_utf16: 16,
                    end_utf16: 17,
                    kind: TokenKind::MathDelimiter,
                },
            ]
        );

        // Multi-line $$ block transitions Normal -> InMathBlock -> Normal.
        let (s0, st0) = highlight_line_with_state("$$", LineState::Normal);
        assert_eq!(st0, LineState::InMathBlock);
        assert_eq!(s0[0].kind, TokenKind::MathDelimiter);

        let (s1, st1) = highlight_line_with_state(r"\frac{a}{b}", st0);
        assert_eq!(st1, LineState::InMathBlock);
        assert_eq!(s1[0].kind, TokenKind::MathContent);

        let (s2, st2) = highlight_line_with_state("$$", st1);
        assert_eq!(st2, LineState::Normal);
        assert_eq!(s2[0].kind, TokenKind::MathDelimiter);

        // Single-line display math stays Normal.
        let (single_spans, single_state) =
            highlight_line_with_state("$$a + b$$", LineState::Normal);
        assert_eq!(single_state, LineState::Normal);
        assert_eq!(single_spans.len(), 3);
        assert_eq!(single_spans[1].kind, TokenKind::MathContent);

        // Inline `\(...\)` and `\[...\]` delimiters and multi-line `\[ ... \]` state tracking.
        let paren_line = r"Slope \(y'\) and \[x^2\]";
        let paren_spans = highlight_line(paren_line);
        assert_strictly_ascending_non_overlapping(paren_line, &paren_spans);
        assert_eq!(
            paren_spans
                .iter()
                .filter(|s| s.kind == TokenKind::MathDelimiter)
                .count(),
            4
        );
        assert_eq!(
            paren_spans
                .iter()
                .filter(|s| s.kind == TokenKind::MathContent)
                .count(),
            2
        );

        let (b0, bst0) = highlight_line_with_state(r"\[", LineState::Normal);
        assert_eq!(bst0, LineState::InBracketMathBlock);
        assert_eq!(b0[0].kind, TokenKind::MathDelimiter);
        let (b1, bst1) = highlight_line_with_state(r"y' = 2x", bst0);
        assert_eq!(bst1, LineState::InBracketMathBlock);
        assert_eq!(b1[0].kind, TokenKind::MathContent);
        let (b2, bst2) = highlight_line_with_state(r"\]", bst1);
        assert_eq!(bst2, LineState::Normal);
        assert_eq!(b2[0].kind, TokenKind::MathDelimiter);

        // Blank line exits unclosed `InBracketMathBlock`, and escaped links do not open it.
        assert_eq!(
            scan_line_state("", LineState::InBracketMathBlock),
            LineState::Normal
        );
        assert_eq!(
            scan_line_state(r"\[Read docs](https://linum.app)", LineState::Normal),
            LineState::Normal
        );
        assert_eq!(
            scan_line_state(r"\[ `\]`", LineState::Normal),
            LineState::InBracketMathBlock
        );
    }
}
