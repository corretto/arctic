# Why the pixel comparison was changed

This document explains the reasons behind the edge tolerant pixel check, the vertical alignment and the background
mask. For how each feature works and how to configure it, see the individual documents:

- [`edge-pixel-check.md`](edge-pixel-check.md)
- [`vertical-alignment.md`](vertical-alignment.md)
- [`background-mask.md`](background-mask.md)

## The problem

Arctic plays back a recorded GUI test and compares screenshots of the application against the screenshots taken during
the recording. The `pixel` comparator decides whether they match.

A recording is only useful if it can be played back somewhere other than where it was made, for example on another
macOS version, another display setup or a machine with other applications running. In practice, a playback on a
different machine produces screenshots that are **visually the same to a person but differ pixel by pixel**. The
differences that were seen are:

| Cause | Effect on the screenshot |
|---|---|
| Different font rasterisation, font size or anti-aliasing | Glyph strokes move by a pixel or are thicker or thinner |
| Different window corner rounding or border drawing | Pixels at the corners and the border change |
| Different menu bar and window decoration height | The whole test window sits a few pixels higher or lower |
| A stray application, desktop widget or notification behind the test window | Pixels that were empty workbench in the recording now show something else |
| Drop shadows cast over whatever is behind the window | The shadow is a different color over a different background |

Each of these makes the comparison fail even though nothing is wrong with the application under test. The result is
false failures: a developer has to open the review, see that the screenshots are the same, and either re-record or
ignore the failure. Re-recording on every platform hides the problem for that platform only, and the recordings need to
be redone whenever the environment changes.

## Why the existing checks were not enough

The checks that already existed each cover part of the problem, but none covers moved edges, moved windows or a
foreign background.

| Existing check | Why it does not help here |
|---|---|
| `strict` | Any different pixel fails. |
| `fuzzy` | Tolerates a small deviation per RGB component (default 8). A black glyph pixel against a light background differs by about 200, so a shifted glyph still fails. |
| `cluster` | Tolerates isolated failing pixels. The strokes of a glyph are dense, so their failures form clusters and fail. |
| `confidence` | A gate on the ratio of matching pixels. It can reject an image, but it cannot accept one. |

Raising `fuzzy.tolerance` until a shifted glyph passed would also let real color errors in flat areas pass. That is
the wrong trade: the tolerance has to be applied **where the differences are expected**, not everywhere.

## Why three separate features

The differences above have different causes, so each feature handles one cause and stays out of the way of the others.
Every feature is off by default and optional, so existing setups behave exactly as before.

### Edge tolerant check: text and borders that moved slightly

**Goal:** accept a screenshot where only text or borders were drawn a little differently, and still fail when real
content changes.

**Why this approach:**
- The difference is concentrated at edges. Flat areas of color should not change at all, so the check stays strict
  there. A wrong color inside a colored shape still fails.
- Near an edge, a pixel is accepted only if its color exists close by in the other image, **and** the other image's
  color exists close by in this one. Checking both directions is what separates a moved glyph from a glyph that is
  missing or recolored.
- Anti-aliasing produces colors that are a blend of two neighbours. The check therefore also accepts colors on the line
  between two nearby colors, which is how a rounded corner drawn differently can still match.
- Safeguards limit how much can be excused (`edge.maxExcused`, `edge.maxUnexcused`) so that a large regression is not
  waved through.
- `edge.patch.maxShift` handles a region that moved as one block, such as a dialog the test places itself. That
  region does not move with the rest of the window, so the whole-image alignment cannot fix it.

### Vertical alignment: the whole window is a few pixels off

**Goal:** line the playback image up with the recording when the test window sits higher or lower.

**Why this approach:**
- When the whole window is shifted, every pixel below its top differs. No per-pixel tolerance can fix that without also
  hiding real differences, so the displacement has to be found and corrected first.
- The window itself cannot be located reliably. Shades can cover parts of it, its size changes between tests, and
  unrelated windows can appear. The aligner therefore works from the horizontal edges of the recorded image and picks
  the shift that explains the most of them.
- It only moves the image when the shift is clearly better than not moving it, so an almost flat image or an
  unrelated difference does not cause a wrong correction.
- Only the images used by the pixel checks and the review are aligned. The hash check and the images saved to disk stay
  original, so recordings and failure evidence are not altered.

### Background mask: something unrelated behind the window

**Goal:** ignore whatever appears where the recording showed only empty workbench.

**Why this approach:**
- Arctic already stores the workbench color with each screenshot check, and the recorded image shows where that
  color was visible. The mask can be derived from those two on every comparison, so **no new data is stored and
  existing recordings work unchanged**.
- The mask is built from the recorded image only, so what is on screen during playback cannot influence it.
- A margin around the background covers the window border, which shifts with the window and is blended with whatever
  is behind it.
- Drop shadows are darkened workbench color, so they are not matched by the plain background color. They are masked
  only when connected to the background, which keeps dark parts of the window itself checked.
- Boundary strips cover the corners of the window that holds the workbench. On macOS these show the desktop that was
  behind the window during recording, and they are not workbench color.

## Why they are designed to work together

| Situation | Feature that handles it |
|---|---|
| Something unrelated shows behind the window | Background mask |
| The window or its text is shifted by a pixel or two over the same background | Edge check |
| The whole window is a few pixels higher or lower | Vertical alignment |
| A dialog is placed some pixels away from where it was recorded | Edge check with `edge.patch.maxShift` |
| Corner rounding differs over the same background | Edge check |
| Corner rounding differs over a different background | Mask margin |
| The workbench title bar moves after alignment | Mask `boundary.top` |

None of them requires the others. They are independent so that a team can enable only what its environment needs.

## Design principles

- **Opt in, off by default.** Existing behavior and existing `player.properties` files do not change.
- **No change to recordings.** Everything is derived at comparison time from data that was already stored.
- **Tolerate where differences are expected.** Edges, window borders and known background are loosened. Flat areas
  and window content stay strict.
- **Bounded tolerance.** Each feature has limits, so a real regression cannot pass just because the tolerance exists.
- **Visible in the review.** The review GUI shows what was excused, patched, masked or shifted, so a person can see
  why a comparison passed.

## Trade-offs and what to watch

These features make the comparison less strict by design, so they carry risks that are documented in each feature's
limitations section:

- The `edge` check compares colors, not shapes. A small text change, such as `50` against `55`, can pass. Do not rely on
  it where the text content matters, and record an alternative image instead.
- The background mask ignores any content drawn in the workbench color inside the window.
- Vertical alignment corrects only vertical displacement, and moves the whole image as one.
- The default thresholds were only tried on a few macOS comparisons of Swing dialogs. They are starting points, and
  they should be tuned with known-same and known-different pairs from the target environment.
- A larger tolerance hides more. Keep `edge.radius`, `background.margin` and the other values as small as the
  observed differences allow.
