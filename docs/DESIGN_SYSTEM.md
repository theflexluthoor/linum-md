# Linum MD Design System

## 1. Visual Identity and Two-Layer Separation

**Linum MD** strictly separates its visual presentation into two distinct layers:

1. **Application Chrome (*Noble Sage Linen* & *Deep Pine*):** the top bar, start screen, recent file list, dialogs, settings, and mode toggle pill use a calm, refined botanical palette – soft sage-linen in daylight (with zero beige/peach tint) and deep clean forest green at night (with zero murky swamp undertone).
2. **Document Canvas (*Standard Document Canvas*):** the document itself always renders on a **strict standard high-contrast surface** – pure white `#FFFFFF` paper with pure black `#000000` ink in Light mode (ensuring 1:1 fidelity with PDF export and printing) and pure AMOLED black `#000000` with pure white `#FFFFFF` text in Dark mode.

Interface principles:
- **Document first:** the minimalist top bar hides during reading and returns with a gentle tap.
- **Accidental-edit protection:** **Reading** mode is strictly read-only; switching **Reading <-> Editing** takes a single tap on the mode pill with immediate tactile feedback.
- **Zero visual clutter:** subtle `1 dp` hairlines and clean tonal contrast separate the chrome from the document sheet without heavy drop shadows.

---

## 2. Color Palette

### Light Theme – *Noble Sage Linen* Chrome + *Pure Paper* Document

#### Application Chrome

| Token | Hex | Role |
|---|---|---|
| `linum_surface` | `#F2F4EE` | Start screen, settings, and general chrome surfaces |
| `linum_surface_container` | `#E6EBE0` | Document top bar and bottom toolbars (noble sage-linen) |
| `linum_surface_container_high` | `#D9E0D1` | Recent document cards and active list items |
| `linum_primary` | `#475D43` | Primary accent – deep botanical olive |
| `linum_on_primary` | `#FFFFFF` | Text and icons on primary accent |
| `linum_primary_container` | `#CEDAC8` | Mode pill ("Reading / Editing") background |
| `linum_on_primary_container` | `#1D2B1B` | Text inside `primaryContainer` |
| `linum_secondary` | `#626E5E` | Secondary accent – mineral slate |
| `linum_on_surface` | `#1C211B` | Primary chrome text |
| `linum_on_surface_variant` | `#4E564B` | Secondary chrome labels and metadata |
| `linum_outline_variant` | `#C8D0C0` | Hairline dividers (`1 dp`) between chrome and document |
| `linum_error` | `#A6443A` | Muted terracotta for save/IO errors |

#### Document Canvas (Standard Reading & PDF Export)

| Theme Attribute | Hex | Role |
|---|---|---|
| `linumDocBackground` | `#FFFFFF` | Pure white document background |
| `linumDocText` | `#000000` | Pure black primary text (21:1 contrast) |
| `linumDocTextSecondary` | `#4A4A4A` | Secondary document text, blockquotes, subtle syntax markers |
| `linumDocCodeBackground` | `#F4F6F2` | Subtle background for fenced and inline code |
| `linumDocDivider` | `#E0E0E0` | Horizontal rules (`---`) and table borders |
| `linumSyntaxMarker` / `linumSyntaxAccent` | `#5A6E56` / `#475D43` | Heading `#`, table `|`, blockquotes `>`, list markers, fence language |
| `linumSyntaxLink` / `linumSyntaxLinkUrl` | `#29527A` / `#496684` | Link text, task markers `[ ]`/`[x]`, and underlined URLs |
| `linumSyntaxCodeText` / `linumSyntaxCodeBg` | `#1F2E1D` / `#14475D43` | Code ink and translucent selection-safe code tint |
| `linumSyntaxHtml` / `linumSyntaxPunctuation` | `#765334` / `#707070` | HTML tags/comments and quiet Markdown punctuation |

---

### Dark Theme – *Deep Pine* Chrome + *Pure Black* Document

#### Application Chrome

| Token | Hex | Role |
|---|---|---|
| `linum_surface` | `#101714` | Deep pine-charcoal background for chrome screens |
| `linum_surface_container` | `#16221C` | Top and bottom toolbars (*Deep Pine* dark green) |
| `linum_surface_container_high` | `#1E2E26` | Cards and highlighted menu items |
| `linum_primary` | `#8FB89D` | Primary accent – soft jade / eucalyptus |
| `linum_on_primary` | `#0E1F16` | Text and icons on primary accent |
| `linum_primary_container` | `#253D30` | Active mode pill background |
| `linum_on_primary_container` | `#DCECE2` | Text inside `primaryContainer` |
| `linum_secondary` | `#9AB0A2` | Muted misty sage secondary accent |
| `linum_on_surface` | `#ECF2EE` | Primary chrome text |
| `linum_on_surface_variant` | `#99ACA0` | Secondary chrome metadata and labels |
| `linum_outline_variant` | `#27382F` | Subtle hairline dividers |
| `linum_error` | `#E0867B` | Soft coral for error states |

#### Document Canvas (True AMOLED Black)

| Theme Attribute | Hex | Role |
|---|---|---|
| `linumDocBackground` | `#000000` | Pure AMOLED black document background |
| `linumDocText` | `#FFFFFF` | Pure white primary text (21:1 contrast) |
| `linumDocTextSecondary` | `#B3B3B3` | Secondary document text, blockquotes, syntax markers |
| `linumDocCodeBackground` | `#111513` | Understated dark background for code blocks |
| `linumDocDivider` | `#262626` | Horizontal rules and table borders |
| `linumSyntaxMarker` / `linumSyntaxAccent` | `#7DA38A` / `#8FB89D` | Heading `#`, table `|`, blockquotes `>`, list markers, fence language |
| `linumSyntaxLink` / `linumSyntaxLinkUrl` | `#8AB4E1` / `#7596B8` | Link text, task markers `[ ]`/`[x]`, and underlined URLs |
| `linumSyntaxCodeText` / `linumSyntaxCodeBg` | `#D7E2DA` / `#268FB89D` | Code ink and translucent selection-safe code tint |
| `linumSyntaxHtml` / `linumSyntaxPunctuation` | `#CFA782` / `#8A8A8A` | HTML tags/comments and quiet Markdown punctuation |

---

## 3. Typography and Reading Rhythm

- **Base body text size:** `16 sp` at `100%` zoom, with `1.55x` line height in Reading mode and `1.45x` in Editing mode.
- **Measure / line width:** capped at `68–72` characters (`maxWidth = 680 dp` centered) on tablets, with comfortable `20 dp` horizontal margins on phones.
- **Headings H1–H6:** balanced typographic hierarchy with generous top spacing and tight bottom spacing.
- **Monospace typeface:** clean alignment for inline code, fenced code blocks (with horizontal scroll for long lines), and optional monospace editing.

---

## 4. Motion and Haptics

- **Reading <-> Editing switch:** crisp `130 ms` cross-fade (`FastOutSlowInInterpolator`) paired with subtle tactile feedback (`HapticFeedbackConstants.CLOCK_TICK`).
- **Pinch-to-Zoom:** smooth visual response throughout the gesture plus a compact floating zoom badge (`115%`) that fades out `900 ms` after release.
