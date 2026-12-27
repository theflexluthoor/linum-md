//! Comprehensive unit, golden wire codec, and adversarial fuzzing tests for `linum-math`.

use linum_math::{
    AccentKind, FracStyle, MAX_AST_DEPTH, MAX_AST_NODES, MAX_LATEX_INPUT_BYTES, MathCodecError,
    MathNode, MathTextStyle, MatrixKind, decode_math_node_slice, encode_math_node, parse_latex,
};

fn roundtrip(latex: &str) -> MathNode {
    let ast = parse_latex(latex);
    let mut bytes = Vec::new();
    let enc = encode_math_node(&mut bytes, &ast);
    assert!(enc.is_ok(), "encode failed for {latex:?}: {enc:?}");
    let decoded = decode_math_node_slice(&bytes);
    assert_eq!(decoded, Ok(ast.clone()), "roundtrip mismatch for {latex:?}");
    ast
}

#[test]
fn parses_quadratic_formula_with_frac_sqrt_and_scripts() {
    let ast = roundtrip(r"x = \frac{-b \pm \sqrt{b^2 - 4ac}}{2a}");
    assert!(matches!(&ast, MathNode::Row(_)));
    if let MathNode::Row(items) = ast {
        assert_eq!(items.len(), 3);
        assert_eq!(
            items[0],
            MathNode::Atom {
                text: "x".to_string(),
                style: MathTextStyle::Italic,
            }
        );
        assert_eq!(
            items[1],
            MathNode::Atom {
                text: "=".to_string(),
                style: MathTextStyle::Relation,
            }
        );
        assert!(matches!(
            &items[2],
            MathNode::Frac {
                style: FracStyle::Auto,
                ..
            }
        ));
    }
}

#[test]
fn parses_limits_big_ops_and_overrides() {
    let sum = roundtrip(r"\sum_{i=1}^{\infty} \frac{1}{i^2}");
    assert!(matches!(
        &sum,
        MathNode::Row(items)
            if matches!(
                items.first(),
                Some(MathNode::Scripts {
                    limits: true,
                    sub: Some(_),
                    sup: Some(_),
                    ..
                })
            )
    ));

    // Integrals default to side scripts (`limits = false`), overridden by `\limits`.
    let integral_default = roundtrip(r"\int_0^1 x\,dx");
    assert!(matches!(
        &integral_default,
        MathNode::Row(items)
            if matches!(items.first(), Some(MathNode::Scripts { limits: false, .. }))
    ));

    let integral_limits = roundtrip(r"\int\limits_{-\infty}^{\infty} e^{-x^2}\,dx");
    assert!(matches!(
        &integral_limits,
        MathNode::Row(items)
            if matches!(items.first(), Some(MathNode::Scripts { limits: true, .. }))
    ));

    let sum_nolimits = roundtrip(r"\sum\nolimits_{k=0}^n k");
    assert!(matches!(
        &sum_nolimits,
        MathNode::Row(items)
            if matches!(items.first(), Some(MathNode::Scripts { limits: false, .. }))
    ));
}

#[test]
fn parses_matrices_cases_aligned_and_array_col_spec() {
    let pmat = roundtrip(r"\begin{pmatrix} a & b \\ c & d \end{pmatrix}");
    assert!(matches!(
        pmat,
        MathNode::Matrix {
            kind: MatrixKind::Paren,
            ref rows,
        } if rows.len() == 2 && rows[0].len() == 2 && rows[1].len() == 2
    ));

    let cases = roundtrip(r"f(x) = \begin{cases} x^2 & x \ge 0 \\[4pt] -x & x < 0 \end{cases}");
    assert!(matches!(
        &cases,
        MathNode::Row(items)
            if items.iter().any(|n| matches!(
                n,
                MathNode::Matrix {
                    kind: MatrixKind::Cases,
                    rows,
                } if rows.len() == 2
            ))
    ));

    // `\begin{array}{ccc}` must consume `{ccc}` and not leak it into cell (0, 0).
    let arr = roundtrip(r"\begin{array}{ccc} 1 & 2 & 3 \end{array}");
    assert!(matches!(
        &arr,
        MathNode::Matrix {
            kind: MatrixKind::Plain,
            rows,
        } if rows.len() == 1
            && rows[0].len() == 3
            && rows[0][0] == MathNode::Atom {
                text: "1".to_string(),
                style: MathTextStyle::Normal,
            }
    ));
}

#[test]
fn parses_accents_radicals_delimited_primes_and_fonts() {
    let nth_root = roundtrip(r"\sqrt[3]{x + 1}");
    assert!(matches!(nth_root, MathNode::Sqrt { index: Some(_), .. }));

    let vec_box = roundtrip(r"\boxed{\vec{F} = m\vec{a}}");
    assert!(matches!(
        vec_box,
        MathNode::Accent {
            kind: AccentKind::Boxed,
            ..
        }
    ));

    let lr = roundtrip(r"\left( \frac{a}{b} \right]");
    assert!(matches!(
        lr,
        MathNode::Delimited {
            ref left,
            ref right,
            ..
        } if left == "(" && right == "]"
    ));

    let binom = roundtrip(r"\binom{n}{k}");
    assert!(matches!(
        binom,
        MathNode::Delimited {
            ref left,
            ref right,
            ref body,
        } if left == "(" && right == ")" && matches!(**body, MathNode::Frac { style: FracStyle::Binom, .. })
    ));

    let bb = roundtrip(r"\mathbb{R}^n");
    assert!(matches!(
        bb,
        MathNode::Scripts { ref base, .. }
            if matches!(**base, MathNode::Atom { ref text, style: MathTextStyle::Normal } if text == "ℝ")
    ));

    let cal = roundtrip(r"\mathcal{L}");
    assert_eq!(
        cal,
        MathNode::Atom {
            text: "ℒ".to_string(),
            style: MathTextStyle::Normal,
        }
    );

    let prime = roundtrip(r"f''(x)");
    assert!(matches!(
        &prime,
        MathNode::Row(items)
            if matches!(
                items.first(),
                Some(MathNode::Scripts { sup: Some(sup), .. })
                    if matches!(sup.as_ref(), MathNode::Atom { text, .. } if text == "″")
            )
    ));

    let negated = roundtrip(r"x \not\in A \land a \not= b");
    assert!(matches!(
        &negated,
        MathNode::Row(neg_items)
            if neg_items.iter().any(|n| matches!(
                n,
                MathNode::Atom { text, style: MathTextStyle::Relation } if text == "∉"
            )) && neg_items.iter().any(|n| matches!(
                n,
                MathNode::Atom { text, style: MathTextStyle::Relation } if text == "≠"
            ))
    ));
}

#[test]
fn degrades_gracefully_on_adversarial_depth_node_count_and_oversized_inputs() {
    let deep_braces = format!("{}x{}", "{".repeat(500), "}".repeat(500));
    let ast_deep = roundtrip(&deep_braces);
    assert!(matches!(ast_deep, MathNode::Fallback { .. }));

    let deep_fracs = format!("{}1{}", r"\frac{1}{".repeat(80), "}".repeat(80));
    let ast_fracs = roundtrip(&deep_fracs);
    assert!(matches!(ast_fracs, MathNode::Fallback { .. }));

    let huge_nodes = "x + ".repeat(2_000);
    let ast_huge = roundtrip(&huge_nodes);
    assert!(matches!(ast_huge, MathNode::Fallback { .. }));

    let huge_bytes = "a".repeat(MAX_LATEX_INPUT_BYTES + 100);
    let ast_bytes = roundtrip(&huge_bytes);
    assert!(matches!(
        ast_bytes,
        MathNode::Fallback { ref raw } if raw.len() <= 1_024
    ));

    let unclosed_left = roundtrip(r"\left( \frac{1}{2}");
    assert!(matches!(unclosed_left, MathNode::Delimited { .. }));

    let unclosed_env = roundtrip(r"\begin{pmatrix} 1 & 2 \\ 3");
    assert!(matches!(unclosed_env, MathNode::Matrix { .. }));

    // C1 regression: escaped multibyte UTF-8 inside `\sqrt[...]` must never panic on char boundary.
    let _ = roundtrip(r"\sqrt[\α]{x}");
    let _ = roundtrip(r"\sqrt[\🌿]{x}");

    // C2 regression: deeply nested prime+script chains must stay within wire MAX_AST_DEPTH.
    let mut nested = "x".to_string();
    for _ in 0..12 {
        nested = format!("a+x'^{{{nested}}}^2");
    }
    let _ = roundtrip(&nested);

    // I1 regression: unbraced single-token digits (`\frac12`, `x_12`).
    let half = roundtrip(r"\frac12");
    assert!(matches!(
        half,
        MathNode::Frac {
            ref numerator,
            ref denominator,
            ..
        } if **numerator == MathNode::Atom { text: "1".to_string(), style: MathTextStyle::Normal }
            && **denominator == MathNode::Atom { text: "2".to_string(), style: MathTextStyle::Normal }
    ));
    let sub12 = roundtrip("x_12");
    assert!(matches!(sub12, MathNode::Row(ref items) if items.len() == 2));

    // I2 regression: `\left\| v \right\|` preserves double norm bars `‖`.
    let norm = roundtrip(r"\left\| v \right\|");
    assert!(matches!(
        norm,
        MathNode::Delimited {
            ref left,
            ref right,
            ..
        } if left == "‖" && right == "‖"
    ));

    // M6 regression: `\mathbf{a + b}` preserves `BinaryOp` spacing class on `+`.
    let bold_sum = roundtrip(r"\mathbf{a + b}");
    assert!(matches!(
        bold_sum,
        MathNode::Row(ref items)
            if items.len() == 3
                && matches!(&items[1], MathNode::Atom { text, style: MathTextStyle::BinaryOp } if text == "+")
    ));
}

#[test]
fn parses_dddot_cancel_equation_operatorname_star_and_tags() {
    let dddot = roundtrip(r"\dddot{x}");
    assert!(matches!(
        dddot,
        MathNode::Accent {
            kind: AccentKind::Dddot,
            ..
        }
    ));

    let cancel = roundtrip(r"\cancel{x + 1}");
    assert!(matches!(
        cancel,
        MathNode::Accent {
            kind: AccentKind::Cancel,
            ..
        }
    ));

    let eq = roundtrip(r"\begin{equation} a + b = c \end{equation}");
    assert!(matches!(
        eq,
        MathNode::Matrix {
            kind: MatrixKind::Gathered,
            ref rows,
        } if rows.len() == 1
    ));

    let eq_star = roundtrip(r"\begin{equation*} y' = 2x \end{equation*}");
    assert!(matches!(
        eq_star,
        MathNode::Matrix {
            kind: MatrixKind::Gathered,
            ref rows,
        } if rows.len() == 1
    ));

    let op_star = roundtrip(r"\operatorname*{argmax}_x f(x)");
    assert!(matches!(
        op_star,
        MathNode::Row(ref items)
            if matches!(
                &items[0],
                MathNode::Scripts {
                    base,
                    limits: true,
                    ..
                } if matches!(**base, MathNode::BigOp { ref symbol, limits_in_display: true } if symbol == "argmax")
            )
    ));

    let tagged = roundtrip(r"E = mc^2 \tag{1}");
    assert!(matches!(
        tagged,
        MathNode::Tagged {
            starred: false,
            ref tag,
            ..
        } if **tag == MathNode::Atom { text: "1".to_string(), style: MathTextStyle::Normal }
    ));

    let tagged_star = roundtrip(r"E = mc^2 \tag*{A}");
    assert!(matches!(
        tagged_star,
        MathNode::Tagged { starred: true, .. }
    ));

    // Empty `\tag{}` is ignored cleanly rather than producing empty parentheses.
    let empty_tag = roundtrip(r"x = 1 \tag{}");
    assert!(!matches!(empty_tag, MathNode::Tagged { .. }));

    // Text-mode `\tag{Eq. 1}` preserves upright spaces and `\label` is skipped cleanly.
    let text_tag = roundtrip(r"\begin{equation} E = mc^2 \label{eq:1} \tag{Eq. 1} \end{equation}");
    assert!(matches!(
        text_tag,
        MathNode::Tagged {
            starred: false,
            ref tag,
            ..
        } if **tag == MathNode::Atom { text: "Eq. 1".to_string(), style: MathTextStyle::Normal }
    ));

    // Styled prime `\mathbf{y'}` preserves `MathTextStyle::Normal` on the prime atom.
    let bold_prime = roundtrip(r"\mathbf{y'}");
    assert!(matches!(
        bold_prime,
        MathNode::Scripts {
            ref sup,
            ..
        } if matches!(sup.as_deref(), Some(MathNode::Atom { text, style: MathTextStyle::Normal }) if text == "′")
    ));
}

#[test]
fn codec_validates_tagged_starred_byte() {
    // Codec rejects invalid starred byte for TAG_TAGGED (tag 12).
    assert_eq!(
        decode_math_node_slice(&[12, 2, 2, 1, 1, 0, 0, 0, b'x', 2, 1, 1, 0, 0, 0, b'1']),
        Err(MathCodecError::InvalidField("tagged starred must be 0|1"))
    );
}

#[test]
fn codec_rejects_malformed_truncated_overdeep_and_overnode_payloads() {
    assert_eq!(
        decode_math_node_slice(&[]),
        Err(MathCodecError::UnexpectedEof)
    );
    assert_eq!(
        decode_math_node_slice(&[99]),
        Err(MathCodecError::InvalidTag(99))
    );

    // Invalid UTF-8 inside Atom
    assert_eq!(
        decode_math_node_slice(&[2, 1, 2, 0, 0, 0, 0xFF, 0xFE]),
        Err(MathCodecError::InvalidUtf8)
    );

    // Unknown scripts flags
    assert_eq!(
        decode_math_node_slice(&[6, 0x80, 2, 1, 1, 0, 0, 0, b'x']),
        Err(MathCodecError::InvalidField("unknown scripts flags"))
    );

    // Over-deep nested Row tags exceeding MAX_AST_DEPTH
    let mut deep_bytes = Vec::new();
    for _ in 0..=(MAX_AST_DEPTH + 2) {
        deep_bytes.push(1); // TAG_ROW
        deep_bytes.extend_from_slice(&1u16.to_le_bytes());
    }
    deep_bytes.extend_from_slice(&[2, 1, 1, 0, 0, 0, b'x']);
    assert_eq!(
        decode_math_node_slice(&deep_bytes),
        Err(MathCodecError::LimitExceeded("max_depth"))
    );

    // Row declaring MAX_AST_NODES + 1 items
    let mut over_nodes = vec![1];
    over_nodes
        .extend_from_slice(&(u16::try_from(MAX_AST_NODES + 1).unwrap_or(u16::MAX)).to_le_bytes());
    assert_eq!(
        decode_math_node_slice(&over_nodes),
        Err(MathCodecError::LimitExceeded("row_items"))
    );
}

#[test]
fn deterministic_prng_fuzzing_never_panics_and_always_roundtrips() {
    let tokens = [
        "x",
        "y",
        "42",
        "3.14",
        "+",
        "-",
        "=",
        "{",
        "}",
        "_",
        "^",
        "'",
        "&",
        r"\\",
        r"\frac",
        r"\sqrt",
        r"\sqrt[3]",
        r"\sum",
        r"\int",
        r"\limits",
        r"\left(",
        r"\right)",
        r"\left[",
        r"\right.",
        r"\begin{pmatrix}",
        r"\end{pmatrix}",
        r"\begin{cases}",
        r"\end{cases}",
        r"\vec",
        r"\hat",
        r"\boxed",
        r"\mathbb",
        r"\mathcal",
        r"\text",
        r"\alpha",
        r"\beta",
        r"\pi",
        r"\infty",
        r"\le",
        r"\to",
        r"\not=",
        r"\unknown",
        "% comment\n",
        "🌿",
    ];
    let mut state: u64 = 0x517C_C1B7_2722_0A95;
    for _ in 0..1_000 {
        state = state
            .wrapping_mul(6_364_136_223_846_793_005)
            .wrapping_add(1);
        let len = usize::try_from((state >> 32) % 36).unwrap_or(1) + 1;
        let mut expr = String::new();
        for _ in 0..len {
            state = state
                .wrapping_mul(6_364_136_223_846_793_005)
                .wrapping_add(1);
            let idx = usize::try_from((state >> 32) % (tokens.len() as u64)).unwrap_or(0);
            expr.push_str(tokens[idx]);
            expr.push(' ');
        }
        let _ = roundtrip(&expr);
    }
}
