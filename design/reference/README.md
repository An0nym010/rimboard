# RimKeyboard design reference

Source: the user's `RimBoard Keyboard.html` export, supplied September 19, 2026.
Requested project: https://claude.ai/design/p/9c098ed6-3e83-488b-a153-93c809f3b5b9?file=RimKeyboard.dc.html

The Claude Design MCP was not available in this session. No authenticated
project import is claimed. `preview.html` is the unchanged, self-contained
export; open it in a browser. `RimKeyboard.dc.html` is its extracted template
(its UUID resource references require the original bundler). The Modernist
stylesheet and empty component bundle were recovered from the export and read.
The export contains the compiled DC runtime and React, but does not identify
an original `support.js`; that source file could not be verified separately.

## Native implementation

- KeyboardView uses the reference's 11dp corners, function-colored spacebar,
  uniform background and shadow-free pill Enter key.
- The light theme matches the reference's background and function surfaces.
- Existing language layouts, optional number row, borders, custom colors,
  backgrounds and gesture actions continue to use the native implementation.
- Dark hint contrast improvements are retained. The suggestion strip retains
  its adaptive capacity and correction indicator rather than hard-coding the
  mockup's three example words.
- Expanded suggestions now honor the same label-scale preference as the strip,
  including width measurement and rebuilding after a size change.

Device verification: installed an update over the existing online debug build
on Redmi Note 8 without clearing data. Tapped `con` in the setup test field;
suggestions appeared and an upward swipe opened a populated grid. Screenshots
show the user's existing custom palette, number row and live background.

## Separate preview page

Appearance settings now open with controls only. Swipe left or tap Preview to
open the keyboard page; swipe right outside the keyboard or tap Look and feel
to return. Native keyboard gestures are kept inside the preview. Adjacent-page
live animations are paused while the preview is hidden. The branding header
is shown only at the settings root, freeing space on nested screens.

Verified on the connected phone: both swipe directions select the expected
tab, tab taps work, enabling Key borders changes the preview immediately, and
the controls retain their scroll position. Restored Key borders to its original
off value after the test. Selecting an expanded suggestion committed `control`.

Final validation: 59 focused tests passed per flavor, both debug APKs built,
and both debug lint tasks passed (existing warnings remain). The broader test
run was stopped when the preview requirements changed; no full-suite result
is claimed for these changes. The updated online debug APK is installed.
