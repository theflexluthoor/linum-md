//! Comprehensive LaTeX symbol, Greek alphabet, operator, delimiter, and Unicode mathematical
//! style lookup tables.

use crate::model::{AccentKind, MathTextStyle, MatrixKind};

/// Resolved metadata for a LaTeX control sequence (command without leading backslash).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum CommandEntry {
    /// Leaf symbol or operator with its rendered Unicode string and spacing style.
    Symbol(&'static str, MathTextStyle),
    /// Large operator with default display-mode limit stacking preference.
    BigOp(&'static str, bool),
    /// Named upright operator function (e.g., `sin`, `cos`, `log`, `det`).
    FuncName(&'static str, bool),
    /// Explicit horizontal spacing in hundredths of an `em`.
    Space(i16),
    /// Accent / enclosure over a single braced argument.
    Accent(AccentKind),
}

/// Resolves a LaTeX command name (without leading `\`) into a static [`CommandEntry`].
#[allow(clippy::too_many_lines)]
pub(crate) fn lookup_command(name: &str) -> Option<CommandEntry> {
    use CommandEntry::{Accent, BigOp, FuncName, Space, Symbol};
    use MathTextStyle::{BinaryOp, Italic, Normal, Punctuation, Relation};

    match name {
        // --- Lowercase Greek (italic in TeX math mode) ---
        "alpha" => Some(Symbol("α", Italic)),
        "beta" => Some(Symbol("β", Italic)),
        "gamma" => Some(Symbol("γ", Italic)),
        "delta" => Some(Symbol("δ", Italic)),
        "epsilon" => Some(Symbol("ϵ", Italic)),
        "varepsilon" => Some(Symbol("ε", Italic)),
        "zeta" => Some(Symbol("ζ", Italic)),
        "eta" => Some(Symbol("η", Italic)),
        "theta" => Some(Symbol("θ", Italic)),
        "vartheta" => Some(Symbol("ϑ", Italic)),
        "iota" => Some(Symbol("ι", Italic)),
        "kappa" => Some(Symbol("κ", Italic)),
        "varkappa" => Some(Symbol("ϰ", Italic)),
        "lambda" => Some(Symbol("λ", Italic)),
        "mu" => Some(Symbol("μ", Italic)),
        "nu" => Some(Symbol("ν", Italic)),
        "xi" => Some(Symbol("ξ", Italic)),
        "omicron" => Some(Symbol("ο", Italic)),
        "pi" => Some(Symbol("π", Italic)),
        "varpi" => Some(Symbol("ϖ", Italic)),
        "rho" => Some(Symbol("ρ", Italic)),
        "varrho" => Some(Symbol("ϱ", Italic)),
        "sigma" => Some(Symbol("σ", Italic)),
        "varsigma" => Some(Symbol("ς", Italic)),
        "tau" => Some(Symbol("τ", Italic)),
        "upsilon" => Some(Symbol("υ", Italic)),
        "phi" => Some(Symbol("ϕ", Italic)),
        "varphi" => Some(Symbol("φ", Italic)),
        "chi" => Some(Symbol("χ", Italic)),
        "psi" => Some(Symbol("ψ", Italic)),
        "omega" => Some(Symbol("ω", Italic)),

        // --- Uppercase Greek (upright in TeX math mode) ---
        "Gamma" => Some(Symbol("Γ", Normal)),
        "Delta" => Some(Symbol("Δ", Normal)),
        "Theta" => Some(Symbol("Θ", Normal)),
        "Lambda" => Some(Symbol("Λ", Normal)),
        "Xi" => Some(Symbol("Ξ", Normal)),
        "Pi" => Some(Symbol("Π", Normal)),
        "Sigma" => Some(Symbol("Σ", Normal)),
        "Upsilon" => Some(Symbol("Υ", Normal)),
        "Phi" => Some(Symbol("Φ", Normal)),
        "Psi" => Some(Symbol("Ψ", Normal)),
        "Omega" => Some(Symbol("Ω", Normal)),

        // --- Big operators ---
        "sum" => Some(BigOp("∑", true)),
        "prod" => Some(BigOp("∏", true)),
        "coprod" => Some(BigOp("∐", true)),
        "int" => Some(BigOp("∫", false)),
        "iint" => Some(BigOp("∬", false)),
        "iiint" => Some(BigOp("∭", false)),
        "oint" => Some(BigOp("∮", false)),
        "bigcup" => Some(BigOp("⋃", true)),
        "bigcap" => Some(BigOp("⋂", true)),
        "bigvee" => Some(BigOp("⋁", true)),
        "bigwedge" => Some(BigOp("⋀", true)),
        "bigoplus" => Some(BigOp("⨁", true)),
        "bigotimes" => Some(BigOp("⨂", true)),
        "bigodot" => Some(BigOp("⨀", true)),
        "biguplus" => Some(BigOp("⨄", true)),
        "bigsqcup" => Some(BigOp("⨆", true)),

        // --- Named upright operators (bool = stacks limits in display mode) ---
        "lim" => Some(FuncName("lim", true)),
        "limsup" => Some(FuncName("lim sup", true)),
        "liminf" => Some(FuncName("lim inf", true)),
        "sup" => Some(FuncName("sup", true)),
        "inf" => Some(FuncName("inf", true)),
        "max" => Some(FuncName("max", true)),
        "min" => Some(FuncName("min", true)),
        "argmax" => Some(FuncName("arg max", true)),
        "argmin" => Some(FuncName("arg min", true)),
        "det" => Some(FuncName("det", true)),
        "gcd" => Some(FuncName("gcd", true)),
        "Pr" => Some(FuncName("Pr", true)),
        "sin" => Some(FuncName("sin", false)),
        "cos" => Some(FuncName("cos", false)),
        "tan" => Some(FuncName("tan", false)),
        "cot" => Some(FuncName("cot", false)),
        "sec" => Some(FuncName("sec", false)),
        "csc" => Some(FuncName("csc", false)),
        "arcsin" => Some(FuncName("arcsin", false)),
        "arccos" => Some(FuncName("arccos", false)),
        "arctan" => Some(FuncName("arctan", false)),
        "sinh" => Some(FuncName("sinh", false)),
        "cosh" => Some(FuncName("cosh", false)),
        "tanh" => Some(FuncName("tanh", false)),
        "coth" => Some(FuncName("coth", false)),
        "exp" => Some(FuncName("exp", false)),
        "log" => Some(FuncName("log", false)),
        "ln" => Some(FuncName("ln", false)),
        "lg" => Some(FuncName("lg", false)),
        "arg" => Some(FuncName("arg", false)),
        "deg" => Some(FuncName("deg", false)),
        "dim" => Some(FuncName("dim", false)),
        "hom" => Some(FuncName("hom", false)),
        "ker" => Some(FuncName("ker", false)),
        "rank" => Some(FuncName("rank", false)),
        "tr" => Some(FuncName("tr", false)),
        "mod" | "bmod" | "pmod" => Some(FuncName("mod", false)),

        // --- Binary operators ---
        "pm" => Some(Symbol("±", BinaryOp)),
        "mp" => Some(Symbol("∓", BinaryOp)),
        "times" => Some(Symbol("×", BinaryOp)),
        "div" => Some(Symbol("÷", BinaryOp)),
        "cdot" => Some(Symbol("·", BinaryOp)),
        "ast" => Some(Symbol("∗", BinaryOp)),
        "star" => Some(Symbol("⋆", BinaryOp)),
        "circ" => Some(Symbol("∘", BinaryOp)),
        "bullet" => Some(Symbol("•", BinaryOp)),
        "oplus" => Some(Symbol("⊕", BinaryOp)),
        "ominus" => Some(Symbol("⊖", BinaryOp)),
        "otimes" => Some(Symbol("⊗", BinaryOp)),
        "oslash" => Some(Symbol("⊘", BinaryOp)),
        "odot" => Some(Symbol("⊙", BinaryOp)),
        "cup" => Some(Symbol("∪", BinaryOp)),
        "cap" => Some(Symbol("∩", BinaryOp)),
        "setminus" | "smallsetminus" => Some(Symbol("∖", BinaryOp)),
        "uplus" => Some(Symbol("⊎", BinaryOp)),
        "sqcap" => Some(Symbol("⊓", BinaryOp)),
        "sqcup" => Some(Symbol("⊔", BinaryOp)),
        "vee" | "lor" => Some(Symbol("∨", BinaryOp)),
        "wedge" | "land" => Some(Symbol("∧", BinaryOp)),
        "dagger" => Some(Symbol("†", BinaryOp)),
        "ddagger" => Some(Symbol("‡", BinaryOp)),
        "triangleleft" => Some(Symbol("◁", BinaryOp)),
        "triangleright" => Some(Symbol("▷", BinaryOp)),

        // --- Relations & arrows ---
        "le" | "leq" | "leqslant" => Some(Symbol("≤", Relation)),
        "ge" | "geq" | "geqslant" => Some(Symbol("≥", Relation)),
        "ne" | "neq" => Some(Symbol("≠", Relation)),
        "approx" => Some(Symbol("≈", Relation)),
        "equiv" => Some(Symbol("≡", Relation)),
        "sim" => Some(Symbol("∼", Relation)),
        "simeq" => Some(Symbol("≃", Relation)),
        "cong" => Some(Symbol("≅", Relation)),
        "propto" => Some(Symbol("∝", Relation)),
        "ll" => Some(Symbol("≪", Relation)),
        "gg" => Some(Symbol("≫", Relation)),
        "prec" => Some(Symbol("≺", Relation)),
        "succ" => Some(Symbol("≻", Relation)),
        "preceq" => Some(Symbol("⪯", Relation)),
        "succeq" => Some(Symbol("⪰", Relation)),
        "in" => Some(Symbol("∈", Relation)),
        "notin" => Some(Symbol("∉", Relation)),
        "ni" | "owns" => Some(Symbol("∋", Relation)),
        "subset" => Some(Symbol("⊂", Relation)),
        "supset" => Some(Symbol("⊃", Relation)),
        "subseteq" => Some(Symbol("⊆", Relation)),
        "supseteq" => Some(Symbol("⊇", Relation)),
        "nsubseteq" => Some(Symbol("⊈", Relation)),
        "nsupseteq" => Some(Symbol("⊉", Relation)),
        "subsetneq" => Some(Symbol("⊊", Relation)),
        "supsetneq" => Some(Symbol("⊋", Relation)),
        "vdash" => Some(Symbol("⊢", Relation)),
        "dashv" => Some(Symbol("⊣", Relation)),
        "models" | "vDash" => Some(Symbol("⊨", Relation)),
        "perp" => Some(Symbol("⊥", Relation)),
        "parallel" => Some(Symbol("∥", Relation)),
        "mid" => Some(Symbol("∣", Relation)),
        "nmid" => Some(Symbol("∤", Relation)),
        "asymp" => Some(Symbol("≍", Relation)),
        "doteq" => Some(Symbol("≐", Relation)),
        "triangleq" => Some(Symbol("≜", Relation)),
        "colon" => Some(Symbol(":", Punctuation)),
        "to" | "rightarrow" => Some(Symbol("→", Relation)),
        "leftarrow" | "gets" => Some(Symbol("←", Relation)),
        "leftrightarrow" => Some(Symbol("↔", Relation)),
        "Rightarrow" | "implies" => Some(Symbol("⇒", Relation)),
        "Leftarrow" | "impliedby" => Some(Symbol("⇐", Relation)),
        "Leftrightarrow" | "iff" => Some(Symbol("⇔", Relation)),
        "longrightarrow" => Some(Symbol("⟶", Relation)),
        "longleftarrow" => Some(Symbol("⟵", Relation)),
        "longleftrightarrow" => Some(Symbol("⟷", Relation)),
        "Longrightarrow" => Some(Symbol("⟹", Relation)),
        "Longleftarrow" => Some(Symbol("⟸", Relation)),
        "Longleftrightarrow" => Some(Symbol("⟺", Relation)),
        "mapsto" => Some(Symbol("↦", Relation)),
        "longmapsto" => Some(Symbol("⟼", Relation)),
        "hookrightarrow" => Some(Symbol("↪", Relation)),
        "hookleftarrow" => Some(Symbol("↩", Relation)),
        "uparrow" => Some(Symbol("↑", Relation)),
        "downarrow" => Some(Symbol("↓", Relation)),
        "updownarrow" => Some(Symbol("↕", Relation)),
        "Uparrow" => Some(Symbol("⇑", Relation)),
        "Downarrow" => Some(Symbol("⇓", Relation)),
        "nearrow" => Some(Symbol("↗", Relation)),
        "searrow" => Some(Symbol("↘", Relation)),
        "swarrow" => Some(Symbol("↙", Relation)),
        "nwarrow" => Some(Symbol("↖", Relation)),
        "rightharpoonup" => Some(Symbol("⇀", Relation)),
        "rightharpoondown" => Some(Symbol("⇁", Relation)),

        // --- Ordinary mathematical symbols ---
        "infty" => Some(Symbol("∞", Normal)),
        "partial" => Some(Symbol("∂", Italic)),
        "nabla" => Some(Symbol("∇", Normal)),
        "forall" => Some(Symbol("∀", Normal)),
        "exists" => Some(Symbol("∃", Normal)),
        "nexists" => Some(Symbol("∄", Normal)),
        "emptyset" | "varnothing" => Some(Symbol("∅", Normal)),
        "neg" | "lnot" => Some(Symbol("¬", Normal)),
        "top" => Some(Symbol("⊤", Normal)),
        "bot" => Some(Symbol("⊥", Normal)),
        "angle" => Some(Symbol("∠", Normal)),
        "measuredangle" => Some(Symbol("∡", Normal)),
        "triangle" | "bigtriangleup" => Some(Symbol("△", Normal)),
        "triangledown" | "bigtriangledown" => Some(Symbol("▽", Normal)),
        "square" | "Box" => Some(Symbol("□", Normal)),
        "blacksquare" | "qed" => Some(Symbol("■", Normal)),
        "diamond" | "Diamond" => Some(Symbol("◇", Normal)),
        "degree" => Some(Symbol("°", Normal)),
        "prime" => Some(Symbol("′", Normal)),
        "hbar" | "hslash" => Some(Symbol("ℏ", Italic)),
        "ell" => Some(Symbol("ℓ", Italic)),
        "imath" => Some(Symbol("ı", Italic)),
        "jmath" => Some(Symbol("ȷ", Italic)),
        "wp" => Some(Symbol("℘", Normal)),
        "Re" => Some(Symbol("ℜ", Normal)),
        "Im" => Some(Symbol("ℑ", Normal)),
        "aleph" => Some(Symbol("ℵ", Normal)),
        "beth" => Some(Symbol("ℶ", Normal)),
        "therefore" => Some(Symbol("∴", Relation)),
        "because" => Some(Symbol("∵", Relation)),
        "checkmark" => Some(Symbol("✓", Normal)),
        "dots" | "ldots" | "dotsc" | "dotsb" | "dotsm" | "dotsi" => Some(Symbol("…", Normal)),
        "cdots" => Some(Symbol("⋯", Normal)),
        "vdots" => Some(Symbol("⋮", Normal)),
        "ddots" => Some(Symbol("⋱", Normal)),
        "backslash" | "textbackslash" => Some(Symbol("\\", Normal)),
        "langle" => Some(Symbol("⟨", Normal)),
        "rangle" => Some(Symbol("⟩", Normal)),
        "lfloor" => Some(Symbol("⌊", Normal)),
        "rfloor" => Some(Symbol("⌋", Normal)),
        "lceil" => Some(Symbol("⌈", Normal)),
        "rceil" => Some(Symbol("⌉", Normal)),
        "lbrace" | "{" => Some(Symbol("{", Normal)),
        "rbrace" | "}" => Some(Symbol("}", Normal)),
        "lvert" | "rvert" | "vert" => Some(Symbol("|", Normal)),
        "lVert" | "rVert" | "Vert" | "|" => Some(Symbol("‖", Normal)),
        "%" => Some(Symbol("%", Normal)),
        "$" => Some(Symbol("$", Normal)),
        "&" => Some(Symbol("&", Normal)),
        "#" => Some(Symbol("#", Normal)),
        "_" => Some(Symbol("_", Normal)),
        "textasciitilde" => Some(Symbol("~", Normal)),
        "textasciicircum" => Some(Symbol("^", Normal)),

        // --- Explicit TeX spacing ---
        "!" => Some(Space(-17)),
        "," | "thinspace" => Some(Space(17)),
        ":" | ">" | "medspace" => Some(Space(22)),
        ";" | "thickspace" => Some(Space(28)),
        " " | "enspace" => Some(Space(50)),
        "quad" => Some(Space(100)),
        "qquad" => Some(Space(200)),

        // --- Accents & enclosures ---
        "hat" | "widehat" => Some(Accent(AccentKind::Hat)),
        "bar" | "overline" => Some(Accent(AccentKind::Bar)),
        "underline" => Some(Accent(AccentKind::Underline)),
        "vec" | "overrightarrow" => Some(Accent(AccentKind::Vec)),
        "tilde" | "widetilde" => Some(Accent(AccentKind::Tilde)),
        "dot" => Some(Accent(AccentKind::Dot)),
        "ddot" => Some(Accent(AccentKind::Ddot)),
        "dddot" => Some(Accent(AccentKind::Dddot)),
        "cancel" => Some(Accent(AccentKind::Cancel)),
        "overbrace" => Some(Accent(AccentKind::Overbrace)),
        "underbrace" => Some(Accent(AccentKind::Underbrace)),
        "boxed" => Some(Accent(AccentKind::Boxed)),

        _ => None,
    }
}

/// Resolves a delimiter token (after `\left`, `\right`, or `\big`..`\Bigg`) into its canonical
/// display glyph (`""` for the invisible `.` delimiter).
pub(crate) fn resolve_delimiter(raw: &str) -> Option<&'static str> {
    match raw {
        "." => Some(""),
        "(" => Some("("),
        ")" => Some(")"),
        "[" | "lbrack" => Some("["),
        "]" | "rbrack" => Some("]"),
        "{" | "lbrace" => Some("{"),
        "}" | "rbrace" => Some("}"),
        "|" | "vert" | "lvert" | "rvert" => Some("|"),
        "||" | "Vert" | "lVert" | "rVert" => Some("‖"),
        "langle" | "<" => Some("⟨"),
        "rangle" | ">" => Some("⟩"),
        "lfloor" => Some("⌊"),
        "rfloor" => Some("⌋"),
        "lceil" => Some("⌈"),
        "rceil" => Some("⌉"),
        "/" => Some("/"),
        "backslash" => Some("\\"),
        "uparrow" => Some("↑"),
        "downarrow" => Some("↓"),
        "updownarrow" => Some("↕"),
        "Uparrow" => Some("⇑"),
        "Downarrow" => Some("⇓"),
        _ => None,
    }
}

/// Resolves `\not` followed by a symbol or command name into its negated Unicode relation.
pub(crate) fn resolve_negated_relation(next: &str) -> Option<&'static str> {
    match next {
        "=" => Some("≠"),
        "<" => Some("≮"),
        ">" => Some("≯"),
        "in" => Some("∉"),
        "ni" => Some("∌"),
        "subset" => Some("⊄"),
        "supset" => Some("⊅"),
        "subseteq" => Some("⊈"),
        "supseteq" => Some("⊉"),
        "equiv" => Some("≢"),
        "approx" => Some("≉"),
        "sim" => Some("≁"),
        "simeq" => Some("≄"),
        "cong" => Some("≇"),
        "le" | "leq" => Some("≰"),
        "ge" | "geq" => Some("≱"),
        "mid" => Some("∤"),
        "parallel" => Some("∦"),
        "exists" => Some("∄"),
        _ => None,
    }
}

/// Maps a LaTeX `\begin{env}` environment name to its [`MatrixKind`] and whether it consumes
/// an immediate column-specification argument (like `\begin{array}{ccc}`).
pub(crate) fn lookup_matrix_env(name: &str) -> Option<(MatrixKind, bool)> {
    match name {
        "matrix" | "smallmatrix" => Some((MatrixKind::Plain, false)),
        "array" => Some((MatrixKind::Plain, true)),
        "pmatrix" | "psmallmatrix" => Some((MatrixKind::Paren, false)),
        "bmatrix" | "bsmallmatrix" => Some((MatrixKind::Bracket, false)),
        "Bmatrix" | "Bsmallmatrix" => Some((MatrixKind::Brace, false)),
        "vmatrix" | "vsmallmatrix" => Some((MatrixKind::Pipe, false)),
        "Vmatrix" | "Vsmallmatrix" => Some((MatrixKind::DoublePipe, false)),
        "cases" | "dcases" | "rcases" => Some((MatrixKind::Cases, false)),
        "aligned" | "align" | "align*" | "split" | "eqnarray" | "eqnarray*" | "flalign"
        | "flalign*" => Some((MatrixKind::Aligned, false)),
        "gathered" | "gather" | "gather*" | "multline" | "multline*" | "equation" | "equation*" => {
            Some((MatrixKind::Gathered, false))
        }
        _ => None,
    }
}

/// Maps ASCII characters to Unicode Mathematical Double-Struck (Blackboard Bold, `\mathbb`).
pub(crate) fn map_blackboard_str(input: &str) -> String {
    input.chars().map(map_blackboard_char).collect()
}

fn map_blackboard_char(ch: char) -> char {
    match ch {
        'C' => 'ℂ',
        'H' => 'ℍ',
        'N' => 'ℕ',
        'P' => 'ℙ',
        'Q' => 'ℚ',
        'R' => 'ℝ',
        'Z' => 'ℤ',
        'A'..='Z' => char::from_u32(0x1D538 + (ch as u32 - 'A' as u32)).unwrap_or(ch),
        'a'..='z' => char::from_u32(0x1D552 + (ch as u32 - 'a' as u32)).unwrap_or(ch),
        '0'..='9' => char::from_u32(0x1D7D8 + (ch as u32 - '0' as u32)).unwrap_or(ch),
        _ => ch,
    }
}

/// Maps ASCII letters to Unicode Mathematical Script / Calligraphic (`\mathcal`, `\mathscr`).
pub(crate) fn map_calligraphic_str(input: &str) -> String {
    input.chars().map(map_calligraphic_char).collect()
}

fn map_calligraphic_char(ch: char) -> char {
    match ch {
        'B' => 'ℬ',
        'E' => 'ℰ',
        'F' => 'ℱ',
        'H' => 'ℋ',
        'I' => 'ℐ',
        'L' => 'ℒ',
        'M' => 'ℳ',
        'R' => 'ℛ',
        'A'..='Z' => char::from_u32(0x1D49C + (ch as u32 - 'A' as u32)).unwrap_or(ch),
        'e' => 'ℯ',
        'g' => 'ℊ',
        'o' => 'ℴ',
        'a'..='z' => char::from_u32(0x1D4B6 + (ch as u32 - 'a' as u32)).unwrap_or(ch),
        _ => ch,
    }
}

/// Maps ASCII letters to Unicode Mathematical Fraktur (`\mathfrak`).
pub(crate) fn map_fraktur_str(input: &str) -> String {
    input.chars().map(map_fraktur_char).collect()
}

fn map_fraktur_char(ch: char) -> char {
    match ch {
        'C' => 'ℭ',
        'H' => 'ℌ',
        'I' => 'ℑ',
        'R' => 'ℜ',
        'Z' => 'ℨ',
        'A'..='Z' => char::from_u32(0x1D504 + (ch as u32 - 'A' as u32)).unwrap_or(ch),
        'a'..='z' => char::from_u32(0x1D51E + (ch as u32 - 'a' as u32)).unwrap_or(ch),
        _ => ch,
    }
}
