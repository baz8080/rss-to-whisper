# HTML, templates and CSS

Adds to `general.md`. Everything there applies. It covers hand-written HTML, templates (Nunjucks,
Thymeleaf, Python string templates) and CSS.

## HTML and templates

- Every value put into HTML is escaped by the repo's one escaping helper (`html.escape` in Python,
  the repo's `esc` in JS) or by the template engine's auto-escaping. Turning auto-escaping off for
  a value needs a comment giving the reason.
- Semantic elements first: `button` for actions, `a` for navigation, headings in order, a `label`
  for every input, `alt` text on every image that carries meaning (`alt=""` for decoration).
- A change to a page is looked at rendered, at phone and desktop widths, before the PR says it
  works. If it was not looked at, say so in the PR's Where to look.

## CSS

1. **Shared looks are one rule.** A look several things share (a bordered card, a plain list, a
   sticky bar) is one rule listing every selector that has it, under a comment naming the look.
   Add a selector to that list rather than writing the look again.
2. **Sizes and colours come from named values** where the repo has them (a spacing scale, custom
   properties, or a shared package's tokens), not new raw `rem` or hex values. The repo's
   `docs/code-style.md` names them. A repo without a scale reuses the sizes it already uses rather
   than inventing new ones.
3. **Class names are words** (`.price-note`, not `.pn`). Compression makes a long name cost next to
   nothing, so nothing minifies them.
4. **Shared UI changes upstream.** Where a repo takes its tokens and components from a shared
   package (for example `statusui`), change the look there, not in the repo's own CSS.

## The cascade trap

Moving a declaration into an earlier shared rule can make it lose to a later rule of equal
specificity that it used to beat. Whenever a declaration moves up the file, look for later rules
with the same specificity touching the same property on the same elements. A computed-style diff
across pages, at phone and desktop widths, light and dark, catches this; reading the diff does not.
