# Writing for the tablet

The tablet is a Boox Note Air 6C: 10.3" colour e-ink (Kaleido 3), 1860 x 2480 at 300 dpi in black, about 150 dpi and muted in colour. It renders markdown natively in pages, draws charts on the device, and shows images. Aim for a page a reader can take in at a glance: one idea per section, numbers as charts or tiles, detail in tables.

## Page and column

| Setting | Text column | Body chars per line (approx.) |
|---|---:|---:|
| Notes shown (default) | 1153 px, 97 mm | 88 at 14 sp |
| Notes hidden | 1636 px, 139 mm | 125 at 14 sp |

- The reader picks body size 12, 14 (default), 16 or 18 sp under **Aa**. A page holds about 65 body lines at 14 sp.
- Write for the narrow column: notes are on by default and the margin holds the comment cards.
- Headings start a new visual group; a block that does not fit moves whole to the next page, so keep any single block shorter than a page.

## Block types

| Need | Use | Limits |
|---|---|---|
| 2 to 8 headline numbers, with change | ```` ```chart ```` `stats` tiles | 3 per row notes on, 4 notes off |
| Compare categories | `bar` chart | up to about 12 labels, 4 series |
| Trend over time | `line` chart | up to 4 series, 60 points |
| Exact values, several dimensions | markdown table | 4 columns notes on, 6 notes off; cells of a few words |
| Architecture, flows | SVG or PNG image next to the doc | shipped by `reader push`, scaled to the column |
| Quick flow, call path | fenced code block | under 80 columns stays at full size; under 120 stays readable; longer lines wrap and break the drawing |
| Why, causation, decisions | prose | two or three sentences per point |
| Full query, long code, raw output, appendix detail | `<details>` fold | collapsed to one tappable row; the reader opens it if they want it |

A fold is GitHub's markup, each tag on its own line with a blank line before the content:

````
<details>
<summary>Full BigQuery query</summary>

```sql
SELECT ...
```

</details>
````

The summary says what is inside, so the collapsed row is useful on its own; put the takeaway in the text above, not inside. `<details open>` starts expanded. Anything renders inside a fold, including tables, charts and nested folds.

## Charts

A fenced block with the info string `chart` and a JSON body:

```chart
{"type": "stats", "items": [{"label": "DB reads", "value": "4,713", "unit": "/s", "delta": "+2.5%", "good": false, "spark": [4580, 4655, 4713]}]}
```

- `stats`: `items` with `label`, `value` (string, pre-formatted), optional `unit`, `delta`, `good` (true green, false red, absent grey), `spark` (numbers). Labels up to about 24 characters (two lines), units up to 6 (`/s`, `ms`, `VMs`); a qualifier like "est." or a range goes in `delta` or the text, not `unit`.
- `bar`: `title`, `unit`, `labels`, `series: [{name, values}]`. Horizontal bars with the value at the end.
- `line`: `title`, `unit`, `x` (labels), `series: [{name, values}]`. The y axis starts at 0 or the minimum, whichever is lower.
- Bad JSON shows a one-line error in place of the chart, so check the block parses.

## Images

- `![caption](relative/path.png)` on its own line. `reader push`/`open` reads local files next to the doc and embeds them in that version, so they reach the tablet over USB or iroh and stay cached offline.
- PNG, JPEG, WebP, GIF, and SVG (rasterised to 1600 px wide with `rsvg-convert`). Keep each under 4 MB. Remote URLs are not fetched; save the file locally.
- Draw at 1600 px wide or more with text at least 18 px in the source, white background, lines 2 px or thicker.
- Mermaid is not supported: the hub has no renderer for it. Draw the diagram as SVG or as a monospace block.

## Colour

| Role | Hex |
|---|---|
| Series 1 | `#1F5FBF` blue |
| Series 2 | `#E05A00` orange |
| Series 3 | `#2B8A3E` green |
| Series 4 | `#862E9C` purple |
| Bad, redlines | `#C62828` |
| Good | `#2B8A3E` |
| Grid, secondary text | `#C4C8CE`, `#5F6670` |

Kaleido 3 mutes colour and halves its resolution, so text and thin lines stay black. Use colour for fills, bars and 3 px or thicker lines, at most four hues per figure, and keep a second cue (label, marker shape, dash) so a figure still reads if colour washes out. Avoid pastels and yellow on white.
