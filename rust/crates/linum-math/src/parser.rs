//! Bounded recursive-descent LaTeX math parser producing a [`MathNode`] tree with strict
//! recursion-depth, node-budget, and matrix-dimension guards.

use crate::model::{
    FracStyle, MAX_AST_DEPTH, MAX_AST_NODES, MAX_FALLBACK_PREVIEW_BYTES, MAX_LATEX_INPUT_BYTES,
    MAX_MATRIX_COLS, MAX_MATRIX_ROWS, MathNode, MathTextStyle,
};
use crate::symbols::{
    CommandEntry, lookup_command, lookup_matrix_env, map_blackboard_str, map_calligraphic_str,
    map_fraktur_str, resolve_delimiter, resolve_negated_relation,
};

/// Parses a LaTeX math expression into a bounded [`MathNode`] AST.
///
/// Guarantees:
/// - Total function: never panics on any UTF-8 input, including malformed or adversarial LaTeX.
/// - Enforces [`MAX_LATEX_INPUT_BYTES`], [`MAX_AST_DEPTH`], [`MAX_AST_NODES`],
///   [`MAX_MATRIX_ROWS`], and [`MAX_MATRIX_COLS`]; expressions exceeding safety limits degrade
///   gracefully to [`MathNode::Fallback`].
pub fn parse_latex(input: &str) -> MathNode {
    let trimmed = input.trim();
    if trimmed.is_empty() {
        return MathNode::Row(Vec::new());
    }
    if trimmed.len() > MAX_LATEX_INPUT_BYTES {
        return MathNode::Fallback {
            raw: truncate_utf8(trimmed, MAX_FALLBACK_PREVIEW_BYTES).to_string(),
        };
    }

    let mut parser = LatexParser::new(trimmed);
    let mut node = parser.parse_sequence(StopCondition::Eof, 0);
    if let Some((tag_node, starred)) = parser.extracted_tag.take() {
        node = MathNode::Tagged {
            body: Box::new(node),
            tag: Box::new(tag_node),
            starred,
        };
    }
    if parser.exceeded_limits || !node.validate_bounds(MAX_AST_DEPTH, MAX_AST_NODES) {
        return MathNode::Fallback {
            raw: truncate_utf8(trimmed, MAX_FALLBACK_PREVIEW_BYTES).to_string(),
        };
    }
    node
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum StopCondition<'a> {
    Eof,
    CloseBrace,
    RightDelimiter,
    MatrixCell(&'a str),
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum FontTransform {
    Style(MathTextStyle),
    Blackboard,
    Calligraphic,
    Fraktur,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum LimitOverride {
    Auto,
    Limits,
    NoLimits,
}

struct LatexParser<'a> {
    input: &'a str,
    bytes: &'a [u8],
    pos: usize,
    node_budget: usize,
    exceeded_limits: bool,
    extracted_tag: Option<(MathNode, bool)>,
}

impl<'a> LatexParser<'a> {
    fn new(input: &'a str) -> Self {
        Self {
            input,
            bytes: input.as_bytes(),
            pos: 0,
            node_budget: 0,
            exceeded_limits: false,
            extracted_tag: None,
        }
    }

    fn charge_node(&mut self) -> bool {
        self.node_budget = self.node_budget.saturating_add(1);
        if self.node_budget > MAX_AST_NODES {
            self.exceeded_limits = true;
            false
        } else {
            true
        }
    }

    fn peek_byte(&self) -> Option<u8> {
        self.bytes.get(self.pos).copied()
    }

    fn skip_ws_and_comments(&mut self) {
        while let Some(b) = self.peek_byte() {
            if b.is_ascii_whitespace() {
                self.pos += 1;
            } else if b == b'%' {
                // Skip TeX comment to end of line.
                while let Some(ch) = self.peek_byte() {
                    self.pos += 1;
                    if ch == b'\n' {
                        break;
                    }
                }
            } else {
                break;
            }
        }
    }

    fn peek_command_name(&self) -> Option<&'a str> {
        if self.peek_byte() != Some(b'\\') {
            return None;
        }
        let rest = &self.input[self.pos + 1..];
        let mut chars = rest.chars();
        let first = chars.next()?;
        if first.is_ascii_alphabetic() {
            let mut end = 1 + first.len_utf8();
            while let Some(b) = self.bytes.get(self.pos + end) {
                if b.is_ascii_alphabetic() {
                    end += 1;
                } else {
                    break;
                }
            }
            Some(&self.input[self.pos + 1..self.pos + end])
        } else {
            Some(&self.input[self.pos + 1..self.pos + 1 + first.len_utf8()])
        }
    }

    fn consume_command_name(&mut self) -> Option<&'a str> {
        let name = self.peek_command_name()?;
        self.pos += 1 + name.len();
        Some(name)
    }

    fn parse_sequence(&mut self, stop: StopCondition<'_>, depth: usize) -> MathNode {
        if depth >= MAX_AST_DEPTH {
            self.exceeded_limits = true;
            return MathNode::Row(Vec::new());
        }

        let mut items: Vec<MathNode> = Vec::new();
        while !self.exceeded_limits {
            self.skip_ws_and_comments();
            if self.pos >= self.bytes.len() {
                break;
            }
            if self.is_at_stop(stop) {
                break;
            }

            // Guard against stray closing brace at top-level.
            if self.peek_byte() == Some(b'}') {
                self.pos += 1;
                continue;
            }

            let Some(atom) = self.parse_scripted_atom(depth + 1) else {
                // Always make forward progress on unrecognized bytes.
                if self.pos < self.bytes.len() {
                    self.advance_char();
                }
                continue;
            };
            items.push(atom);
        }

        collapse_row(items)
    }

    fn is_at_stop(&self, stop: StopCondition<'_>) -> bool {
        match stop {
            StopCondition::Eof => false,
            StopCondition::CloseBrace => self.peek_byte() == Some(b'}'),
            StopCondition::RightDelimiter => self.peek_command_name() == Some("right"),
            StopCondition::MatrixCell(_) => {
                self.peek_byte() == Some(b'&')
                    || matches!(self.peek_command_name(), Some("\\" | "cr" | "end"))
            }
        }
    }

    fn parse_scripted_atom(&mut self, depth: usize) -> Option<MathNode> {
        if depth >= MAX_AST_DEPTH || !self.charge_node() {
            self.exceeded_limits = true;
            return None;
        }

        let base = if matches!(self.peek_byte(), Some(b'_' | b'^' | b'\'')) {
            MathNode::Atom {
                text: String::new(),
                style: MathTextStyle::Normal,
            }
        } else {
            self.parse_primary(depth)?
        };

        let (limit_override, sub, mut sup, prime_count) = self.consume_scripts_and_primes(depth);
        if prime_count > 0 {
            sup = Some(attach_primes(sup, prime_count));
        }

        if sub.is_none() && sup.is_none() {
            return Some(base);
        }
        if !self.charge_node() {
            return None;
        }

        let limits = resolve_script_limits(&base, limit_override);
        Some(MathNode::Scripts {
            base: Box::new(base),
            sub: sub.map(Box::new),
            sup: sup.map(Box::new),
            limits,
        })
    }

    fn consume_scripts_and_primes(
        &mut self,
        depth: usize,
    ) -> (LimitOverride, Option<MathNode>, Option<MathNode>, usize) {
        let mut limit_override = LimitOverride::Auto;
        let mut sub: Option<MathNode> = None;
        let mut sup: Option<MathNode> = None;
        let mut prime_count = 0usize;

        loop {
            self.skip_ws_and_comments();
            if self.exceeded_limits {
                break;
            }
            if let Some(cmd) = self.peek_command_name() {
                if cmd == "limits" {
                    let _ = self.consume_command_name();
                    limit_override = LimitOverride::Limits;
                    continue;
                }
                if cmd == "nolimits" {
                    let _ = self.consume_command_name();
                    limit_override = LimitOverride::NoLimits;
                    continue;
                }
            }
            match self.peek_byte() {
                Some(b'\'') => {
                    while self.peek_byte() == Some(b'\'') {
                        self.pos += 1;
                        prime_count = prime_count.saturating_add(1);
                    }
                }
                Some(b'_') => {
                    self.pos += 1;
                    let arg = self.parse_arg(depth + 1);
                    sub = Some(merge_script(sub, arg));
                }
                Some(b'^') => {
                    self.pos += 1;
                    let arg = self.parse_arg(depth + 1);
                    sup = Some(merge_script(sup, arg));
                }
                _ => break,
            }
        }
        (limit_override, sub, sup, prime_count)
    }

    fn parse_primary(&mut self, depth: usize) -> Option<MathNode> {
        if depth >= MAX_AST_DEPTH {
            self.exceeded_limits = true;
            return None;
        }
        self.skip_ws_and_comments();
        let b = self.peek_byte()?;
        match b {
            b'{' => {
                self.pos += 1;
                let inner = self.parse_sequence(StopCondition::CloseBrace, depth + 1);
                if self.peek_byte() == Some(b'}') {
                    self.pos += 1;
                }
                Some(inner)
            }
            b'\\' => self.parse_command(depth),
            b'~' => {
                self.pos += 1;
                Some(MathNode::Space {
                    width_em_hundredths: 33,
                })
            }
            b'0'..=b'9' => Some(self.parse_number()),
            _ => Some(self.parse_punctuation_or_char(b)),
        }
    }

    fn parse_punctuation_or_char(&mut self, b: u8) -> MathNode {
        match b {
            b'+' => {
                self.pos += 1;
                atom_node("+", MathTextStyle::BinaryOp)
            }
            b'-' => {
                self.pos += 1;
                atom_node("−", MathTextStyle::BinaryOp)
            }
            b'*' => {
                self.pos += 1;
                atom_node("∗", MathTextStyle::BinaryOp)
            }
            b'=' | b'<' | b'>' => {
                self.pos += 1;
                atom_node(&char::from(b).to_string(), MathTextStyle::Relation)
            }
            b',' | b';' => {
                self.pos += 1;
                atom_node(&char::from(b).to_string(), MathTextStyle::Punctuation)
            }
            b':' => {
                self.pos += 1;
                if self.peek_byte() == Some(b'=') {
                    self.pos += 1;
                    atom_node("≔", MathTextStyle::Relation)
                } else {
                    atom_node(":", MathTextStyle::Relation)
                }
            }
            _ => {
                let ch = self.advance_char().unwrap_or(' ');
                let style = if ch.is_alphabetic() {
                    MathTextStyle::Italic
                } else {
                    MathTextStyle::Normal
                };
                atom_node(&ch.to_string(), style)
            }
        }
    }

    fn parse_number(&mut self) -> MathNode {
        let start = self.pos;
        let mut saw_dot = false;
        while let Some(b) = self.peek_byte() {
            if b.is_ascii_digit() {
                self.pos += 1;
            } else if b == b'.'
                && !saw_dot
                && self.bytes.get(self.pos + 1).is_some_and(u8::is_ascii_digit)
            {
                saw_dot = true;
                self.pos += 1;
            } else {
                break;
            }
        }
        MathNode::Atom {
            text: self.input[start..self.pos].to_string(),
            style: MathTextStyle::Normal,
        }
    }

    #[allow(clippy::too_many_lines)]
    fn parse_command(&mut self, depth: usize) -> Option<MathNode> {
        let cmd = self.consume_command_name()?;

        match cmd {
            // --- Fractions & binomials ---
            "frac" | "dfrac" | "tfrac" | "cfrac" => {
                let style = match cmd {
                    "dfrac" | "cfrac" => FracStyle::Display,
                    "tfrac" => FracStyle::Text,
                    _ => FracStyle::Auto,
                };
                let numerator = self.parse_arg(depth + 1);
                let denominator = self.parse_arg(depth + 1);
                return Some(MathNode::Frac {
                    numerator: Box::new(numerator),
                    denominator: Box::new(denominator),
                    style,
                });
            }
            "binom" | "dbinom" | "tbinom" => {
                let numerator = self.parse_arg(depth + 1);
                let denominator = self.parse_arg(depth + 1);
                let stack = MathNode::Frac {
                    numerator: Box::new(numerator),
                    denominator: Box::new(denominator),
                    style: FracStyle::Binom,
                };
                return Some(MathNode::Delimited {
                    left: "(".to_string(),
                    right: ")".to_string(),
                    body: Box::new(stack),
                });
            }
            "stackrel" | "overset" => {
                let over = self.parse_arg(depth + 1);
                let base = self.parse_arg(depth + 1);
                return Some(MathNode::Scripts {
                    base: Box::new(base),
                    sub: None,
                    sup: Some(Box::new(over)),
                    limits: true,
                });
            }
            "underset" => {
                let under = self.parse_arg(depth + 1);
                let base = self.parse_arg(depth + 1);
                return Some(MathNode::Scripts {
                    base: Box::new(base),
                    sub: Some(Box::new(under)),
                    sup: None,
                    limits: true,
                });
            }

            // --- Radicals ---
            "sqrt" => {
                self.skip_ws_and_comments();
                let index = if self.peek_byte() == Some(b'[') {
                    Some(Box::new(self.parse_bracket_arg(depth + 1)))
                } else {
                    None
                };
                let radicand = self.parse_arg(depth + 1);
                return Some(MathNode::Sqrt {
                    index,
                    radicand: Box::new(radicand),
                });
            }

            // --- Delimited groups ---
            "left" => return Some(self.parse_left_right(depth + 1)),
            "right" => {
                // Unmatched \right outside \left: consume its delimiter cleanly.
                let delim = self.parse_delimiter_token();
                return Some(MathNode::Atom {
                    text: delim,
                    style: MathTextStyle::Normal,
                });
            }
            "big" | "Big" | "bigg" | "Bigg" | "bigl" | "bigr" | "bigm" | "Bigl" | "Bigr"
            | "Bigm" | "biggl" | "biggr" | "biggm" | "Biggl" | "Biggr" | "Biggm" => {
                let delim = self.parse_delimiter_token();
                return Some(MathNode::Atom {
                    text: delim,
                    style: MathTextStyle::Normal,
                });
            }

            // --- Environments & ignored single-arg directives ---
            "begin" => return Some(self.parse_environment(depth + 1)),
            "end" | "color" | "label" => {
                let _ = self.read_raw_braced_group();
                return Some(MathNode::Row(Vec::new()));
            }

            // --- Literal text & operator names ---
            "text" | "textrm" | "mbox" | "hbox" => {
                let raw = self.read_raw_braced_group();
                return Some(MathNode::Atom {
                    text: raw,
                    style: MathTextStyle::Normal,
                });
            }
            "textbf" => {
                let raw = self.read_raw_braced_group();
                return Some(MathNode::Atom {
                    text: raw,
                    style: MathTextStyle::Bold,
                });
            }
            "textit" | "emph" => {
                let raw = self.read_raw_braced_group();
                return Some(MathNode::Atom {
                    text: raw,
                    style: MathTextStyle::Italic,
                });
            }
            "texttt" => {
                let raw = self.read_raw_braced_group();
                return Some(MathNode::Atom {
                    text: raw,
                    style: MathTextStyle::Monospace,
                });
            }
            "operatorname" => {
                self.skip_ws_and_comments();
                let is_starred = self.peek_byte() == Some(b'*');
                if is_starred {
                    self.pos += 1;
                }
                let raw = self.read_raw_braced_group();
                let cleaned = raw.replace("\\,", " ").replace("\\;", " ");
                return Some(if is_starred {
                    MathNode::BigOp {
                        symbol: cleaned,
                        limits_in_display: true,
                    }
                } else {
                    MathNode::Atom {
                        text: cleaned,
                        style: MathTextStyle::Normal,
                    }
                });
            }

            // --- Font style transforms ---
            "mathrm" | "rm" => {
                return Some(
                    self.parse_styled_arg(FontTransform::Style(MathTextStyle::Normal), depth + 1),
                );
            }
            "mathit" | "it" => {
                return Some(
                    self.parse_styled_arg(FontTransform::Style(MathTextStyle::Italic), depth + 1),
                );
            }
            "mathbf" | "bf" | "bm" => {
                return Some(
                    self.parse_styled_arg(FontTransform::Style(MathTextStyle::Bold), depth + 1),
                );
            }
            "boldsymbol" => {
                return Some(
                    self.parse_styled_arg(
                        FontTransform::Style(MathTextStyle::BoldItalic),
                        depth + 1,
                    ),
                );
            }
            "mathtt" => {
                return Some(
                    self.parse_styled_arg(
                        FontTransform::Style(MathTextStyle::Monospace),
                        depth + 1,
                    ),
                );
            }
            "mathsf" => {
                return Some(
                    self.parse_styled_arg(
                        FontTransform::Style(MathTextStyle::SansSerif),
                        depth + 1,
                    ),
                );
            }
            "mathbb" | "Bbb" => {
                return Some(self.parse_styled_arg(FontTransform::Blackboard, depth + 1));
            }
            "mathcal" | "mathscr" => {
                return Some(self.parse_styled_arg(FontTransform::Calligraphic, depth + 1));
            }
            "mathfrak" => {
                return Some(self.parse_styled_arg(FontTransform::Fraktur, depth + 1));
            }

            // --- Negation prefix (`\not=`, `\not\in`) ---
            "not" => {
                self.skip_ws_and_comments();
                if let Some(next_cmd) = self.peek_command_name()
                    && let Some(sym) = resolve_negated_relation(next_cmd)
                {
                    let _ = self.consume_command_name();
                    return Some(MathNode::Atom {
                        text: sym.to_string(),
                        style: MathTextStyle::Relation,
                    });
                }
                if let Some(b) = self.peek_byte() {
                    let s = char::from(b).to_string();
                    if let Some(sym) = resolve_negated_relation(&s) {
                        self.pos += 1;
                        return Some(MathNode::Atom {
                            text: sym.to_string(),
                            style: MathTextStyle::Relation,
                        });
                    }
                }
                return Some(MathNode::Atom {
                    text: "\\not".to_string(),
                    style: MathTextStyle::Normal,
                });
            }

            // --- Equation tag (`\tag{1}`, `\tag*{1}`) ---
            "tag" => {
                self.skip_ws_and_comments();
                let starred = self.peek_byte() == Some(b'*');
                if starred {
                    self.pos += 1;
                }
                let raw_tag = self.read_raw_braced_group();
                let trimmed_tag = raw_tag.trim();
                if self.extracted_tag.is_none() && !trimmed_tag.is_empty() {
                    let tag_node = if trimmed_tag.contains('\\')
                        || trimmed_tag.contains('_')
                        || trimmed_tag.contains('^')
                    {
                        let mut sub_parser = LatexParser::new(trimmed_tag);
                        sub_parser.node_budget = self.node_budget;
                        let parsed = sub_parser.parse_sequence(StopCondition::Eof, depth + 1);
                        self.node_budget = sub_parser.node_budget;
                        if sub_parser.exceeded_limits {
                            self.exceeded_limits = true;
                        }
                        parsed
                    } else {
                        MathNode::Atom {
                            text: trimmed_tag.to_string(),
                            style: MathTextStyle::Normal,
                        }
                    };
                    if !is_empty_node(&tag_node) {
                        self.extracted_tag = Some((tag_node, starred));
                    }
                }
                return Some(MathNode::Row(Vec::new()));
            }

            // --- Style directives & color commands (safely ignored/unwrapped for strict canvas) ---
            "displaystyle" | "textstyle" | "scriptstyle" | "scriptscriptstyle" | "limits"
            | "nolimits" | "notag" | "nonumber" => {
                return Some(MathNode::Row(Vec::new()));
            }
            "textcolor" | "colorbox" => {
                let _ = self.read_raw_braced_group();
                return Some(self.parse_arg(depth + 1));
            }
            "hspace" | "mspace" | "kern" => {
                let _ = self.read_raw_braced_group();
                return Some(MathNode::Space {
                    width_em_hundredths: 50,
                });
            }
            "phantom" => {
                let _ = self.read_raw_braced_group();
                return Some(MathNode::Space {
                    width_em_hundredths: 33,
                });
            }
            "\\" | "cr" => {
                self.skip_optional_bracket_arg();
                return Some(MathNode::Space {
                    width_em_hundredths: 50,
                });
            }
            _ => {}
        }

        if let Some(entry) = lookup_command(cmd) {
            return Some(match entry {
                CommandEntry::Symbol(text, style) => MathNode::Atom {
                    text: text.to_string(),
                    style,
                },
                CommandEntry::BigOp(symbol, limits_in_display) => MathNode::BigOp {
                    symbol: symbol.to_string(),
                    limits_in_display,
                },
                CommandEntry::FuncName(symbol, true) => MathNode::BigOp {
                    symbol: symbol.to_string(),
                    limits_in_display: true,
                },
                CommandEntry::FuncName(symbol, false) => MathNode::Atom {
                    text: symbol.to_string(),
                    style: MathTextStyle::Normal,
                },
                CommandEntry::Space(width_em_hundredths) => MathNode::Space {
                    width_em_hundredths,
                },
                CommandEntry::Accent(kind) => {
                    let body = self.parse_arg(depth + 1);
                    MathNode::Accent {
                        kind,
                        body: Box::new(body),
                    }
                }
            });
        }

        // Unknown command: preserve verbatim as upright text without crashing.
        Some(MathNode::Atom {
            text: format!("\\{cmd}"),
            style: MathTextStyle::Normal,
        })
    }

    fn parse_left_right(&mut self, depth: usize) -> MathNode {
        let left = self.parse_delimiter_token();
        let body = self.parse_sequence(StopCondition::RightDelimiter, depth + 1);
        let right = if self.peek_command_name() == Some("right") {
            let _ = self.consume_command_name();
            self.parse_delimiter_token()
        } else {
            String::new()
        };
        MathNode::Delimited {
            left,
            right,
            body: Box::new(body),
        }
    }

    fn parse_delimiter_token(&mut self) -> String {
        self.skip_ws_and_comments();
        if self.peek_byte() == Some(b'\\') {
            if let Some(cmd) = self.consume_command_name() {
                if cmd == "|" {
                    return "‖".to_string();
                }
                if let Some(delim) = resolve_delimiter(cmd) {
                    return delim.to_string();
                }
                return format!("\\{cmd}");
            }
            return String::new();
        }
        if self.bytes.get(self.pos..self.pos + 2) == Some(b"||") {
            self.pos += 2;
            return "‖".to_string();
        }
        if let Some(ch) = self.advance_char() {
            let s = ch.to_string();
            if let Some(delim) = resolve_delimiter(&s) {
                return delim.to_string();
            }
            return s;
        }
        String::new()
    }

    fn parse_environment(&mut self, depth: usize) -> MathNode {
        if depth >= MAX_AST_DEPTH {
            self.exceeded_limits = true;
            return MathNode::Row(Vec::new());
        }
        let env_name = self.read_raw_braced_group();
        let Some((kind, has_col_spec)) = lookup_matrix_env(env_name.trim()) else {
            // Unrecognized environment: parse its body gracefully until \end{...}.
            return self.parse_unknown_environment(env_name.trim(), depth + 1);
        };
        if has_col_spec {
            let _ = self.read_raw_braced_group();
        }

        let mut rows: Vec<Vec<MathNode>> = Vec::new();
        let mut current_row: Vec<MathNode> = Vec::new();

        while !self.exceeded_limits && self.pos < self.bytes.len() {
            let cell = self.parse_sequence(StopCondition::MatrixCell(env_name.trim()), depth + 1);
            if current_row.len() < MAX_MATRIX_COLS {
                current_row.push(cell);
            } else {
                self.exceeded_limits = true;
                break;
            }

            self.skip_ws_and_comments();
            if self.peek_byte() == Some(b'&') {
                self.pos += 1;
                continue;
            }
            if matches!(self.peek_command_name(), Some("\\" | "cr")) {
                let _ = self.consume_command_name();
                self.skip_optional_bracket_arg();
                if rows.len() < MAX_MATRIX_ROWS {
                    rows.push(std::mem::take(&mut current_row));
                } else {
                    current_row.clear();
                    self.exceeded_limits = true;
                    break;
                }
                continue;
            }
            if self.peek_command_name() == Some("end") {
                let _ = self.consume_command_name();
                let _ = self.read_raw_braced_group();
                break;
            }
            break;
        }

        if !current_row.is_empty() && rows.len() < MAX_MATRIX_ROWS {
            let is_trailing_empty =
                !rows.is_empty() && current_row.len() == 1 && is_empty_node(&current_row[0]);
            if !is_trailing_empty {
                rows.push(current_row);
            }
        }

        MathNode::Matrix { kind, rows }
    }

    fn parse_unknown_environment(&mut self, env_name: &str, depth: usize) -> MathNode {
        let mut items = Vec::new();
        while !self.exceeded_limits && self.pos < self.bytes.len() {
            let chunk = self.parse_sequence(StopCondition::MatrixCell(env_name), depth + 1);
            if !is_empty_node(&chunk) {
                items.push(chunk);
            }
            self.skip_ws_and_comments();
            if self.peek_command_name() == Some("end") {
                let _ = self.consume_command_name();
                let _ = self.read_raw_braced_group();
                break;
            }
            if self.peek_byte() == Some(b'&') {
                self.pos += 1;
            } else if matches!(self.peek_command_name(), Some("\\" | "cr")) {
                let _ = self.consume_command_name();
                self.skip_optional_bracket_arg();
            } else {
                break;
            }
        }
        collapse_row(items)
    }

    fn parse_arg(&mut self, depth: usize) -> MathNode {
        if depth >= MAX_AST_DEPTH {
            self.exceeded_limits = true;
            return MathNode::Row(Vec::new());
        }
        self.skip_ws_and_comments();
        if self.peek_byte() == Some(b'{') {
            self.pos += 1;
            let inner = self.parse_sequence(StopCondition::CloseBrace, depth + 1);
            if self.peek_byte() == Some(b'}') {
                self.pos += 1;
            }
            return inner;
        }
        // Standard TeX: an unbraced digit argument consumes exactly one token (`\frac12`, `x_12`).
        if let Some(b @ b'0'..=b'9') = self.peek_byte() {
            self.pos += 1;
            return atom_node(&char::from(b).to_string(), MathTextStyle::Normal);
        }
        self.parse_primary(depth + 1)
            .unwrap_or_else(|| MathNode::Row(Vec::new()))
    }

    fn parse_bracket_arg(&mut self, depth: usize) -> MathNode {
        if self.peek_byte() != Some(b'[') {
            return MathNode::Row(Vec::new());
        }
        self.pos += 1;
        let start = self.pos;
        let mut brace_depth = 0usize;
        while let Some(b) = self.peek_byte() {
            match b {
                b'\\' => {
                    // Advance past `\` and one full UTF-8 scalar value to stay on char boundaries.
                    self.pos += 1;
                    let _ = self.advance_char();
                }
                b'{' => {
                    brace_depth += 1;
                    self.pos += 1;
                }
                b'}' => {
                    brace_depth = brace_depth.saturating_sub(1);
                    self.pos += 1;
                }
                b']' if brace_depth == 0 => {
                    let slice = &self.input[start..self.pos];
                    self.pos += 1;
                    let mut sub = LatexParser::new(slice);
                    let node = sub.parse_sequence(StopCondition::Eof, depth);
                    self.node_budget = self.node_budget.saturating_add(sub.node_budget);
                    if sub.exceeded_limits || self.node_budget > MAX_AST_NODES {
                        self.exceeded_limits = true;
                    }
                    return node;
                }
                _ => {
                    self.advance_char();
                }
            }
        }
        MathNode::Row(Vec::new())
    }

    fn skip_optional_bracket_arg(&mut self) {
        self.skip_ws_and_comments();
        if self.peek_byte() != Some(b'[') {
            return;
        }
        let saved = self.pos;
        self.pos += 1;
        while let Some(b) = self.peek_byte() {
            self.pos += 1;
            if b == b']' {
                return;
            }
            if b == b'\n' || self.pos - saved > 32 {
                self.pos = saved;
                return;
            }
        }
        self.pos = saved;
    }

    fn read_raw_braced_group(&mut self) -> String {
        self.skip_ws_and_comments();
        if self.peek_byte() != Some(b'{') {
            return self
                .advance_char()
                .map(|c| c.to_string())
                .unwrap_or_default();
        }
        self.pos += 1;
        let mut out = String::new();
        let mut brace_depth = 1usize;
        while let Some(ch) = self.advance_char() {
            match ch {
                '{' => {
                    brace_depth += 1;
                    out.push('{');
                }
                '}' => {
                    brace_depth -= 1;
                    if brace_depth == 0 {
                        break;
                    }
                    out.push('}');
                }
                '\\' => {
                    if let Some(next) = self.advance_char() {
                        match next {
                            '{' | '}' | '%' | '$' | '&' | '#' | '_' | ' ' => out.push(next),
                            _ => {
                                out.push('\\');
                                out.push(next);
                            }
                        }
                    }
                }
                _ => out.push(ch),
            }
        }
        out
    }

    fn parse_styled_arg(&mut self, transform: FontTransform, depth: usize) -> MathNode {
        let mut node = self.parse_arg(depth + 1);
        apply_font_transform(&mut node, transform);
        node
    }

    fn advance_char(&mut self) -> Option<char> {
        let ch = self.input[self.pos..].chars().next()?;
        self.pos += ch.len_utf8();
        Some(ch)
    }
}

fn apply_font_transform(node: &mut MathNode, transform: FontTransform) {
    match node {
        MathNode::Atom { text, style } => {
            if matches!(
                style,
                MathTextStyle::BinaryOp | MathTextStyle::Relation | MathTextStyle::Punctuation
            ) || is_prime_only(text)
            {
                return;
            }
            match transform {
                FontTransform::Style(target_style) => *style = target_style,
                FontTransform::Blackboard => {
                    *text = map_blackboard_str(text);
                    *style = MathTextStyle::Normal;
                }
                FontTransform::Calligraphic => {
                    *text = map_calligraphic_str(text);
                    *style = MathTextStyle::Normal;
                }
                FontTransform::Fraktur => {
                    *text = map_fraktur_str(text);
                    *style = MathTextStyle::Normal;
                }
            }
        }
        MathNode::Row(items) => {
            for item in items {
                apply_font_transform(item, transform);
            }
        }
        MathNode::Scripts { base, sub, sup, .. } => {
            apply_font_transform(base, transform);
            if let Some(s) = sub {
                apply_font_transform(s, transform);
            }
            if let Some(s) = sup {
                apply_font_transform(s, transform);
            }
        }
        MathNode::Frac {
            numerator,
            denominator,
            ..
        } => {
            apply_font_transform(numerator, transform);
            apply_font_transform(denominator, transform);
        }
        MathNode::Sqrt { index, radicand } => {
            if let Some(i) = index {
                apply_font_transform(i, transform);
            }
            apply_font_transform(radicand, transform);
        }
        MathNode::Delimited { body, .. }
        | MathNode::Accent { body, .. }
        | MathNode::Tagged { body, .. } => {
            apply_font_transform(body, transform);
        }
        MathNode::Matrix { rows, .. } => {
            for row in rows {
                for cell in row {
                    apply_font_transform(cell, transform);
                }
            }
        }
        MathNode::Space { .. } | MathNode::BigOp { .. } | MathNode::Fallback { .. } => {}
    }
}

fn is_prime_only(text: &str) -> bool {
    !text.is_empty() && text.chars().all(|ch| matches!(ch, '′' | '″' | '‴'))
}

fn atom_node(text: &str, style: MathTextStyle) -> MathNode {
    MathNode::Atom {
        text: text.to_string(),
        style,
    }
}

fn attach_primes(sup: Option<MathNode>, prime_count: usize) -> MathNode {
    let prime_text = match prime_count {
        1 => "′".to_string(),
        2 => "″".to_string(),
        3 => "‴".to_string(),
        n => "′".repeat(n.min(8)),
    };
    let prime_node = atom_node(&prime_text, MathTextStyle::Normal);
    match sup {
        None => prime_node,
        Some(MathNode::Row(mut items)) => {
            items.insert(0, prime_node);
            MathNode::Row(items)
        }
        Some(existing) => MathNode::Row(vec![prime_node, existing]),
    }
}

fn resolve_script_limits(base: &MathNode, limit_override: LimitOverride) -> bool {
    let default_limits = matches!(
        base,
        MathNode::BigOp {
            limits_in_display: true,
            ..
        } | MathNode::Accent {
            kind: crate::model::AccentKind::Overbrace | crate::model::AccentKind::Underbrace,
            ..
        }
    );
    match limit_override {
        LimitOverride::Limits => true,
        LimitOverride::NoLimits => false,
        LimitOverride::Auto => default_limits,
    }
}

fn merge_script(existing: Option<MathNode>, next: MathNode) -> MathNode {
    match existing {
        None => next,
        Some(MathNode::Row(mut items)) => {
            items.push(next);
            MathNode::Row(items)
        }
        Some(prev) => MathNode::Row(vec![prev, next]),
    }
}

fn is_empty_node(node: &MathNode) -> bool {
    matches!(node, MathNode::Row(items) if items.is_empty())
}

fn collapse_row(mut items: Vec<MathNode>) -> MathNode {
    items.retain(|n| !is_empty_node(n));
    if items.len() == 1 {
        return items.remove(0);
    }
    MathNode::Row(items)
}

fn truncate_utf8(input: &str, max_bytes: usize) -> &str {
    if input.len() <= max_bytes {
        return input;
    }
    let mut end = max_bytes;
    while end > 0 && !input.is_char_boundary(end) {
        end -= 1;
    }
    &input[..end]
}
