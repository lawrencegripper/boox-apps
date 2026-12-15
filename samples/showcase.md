# Reader showcase

Every block type the tablet renders, so a session can see what lands well before writing a real doc.

## Headline numbers

```chart
{"type": "stats", "items": [
  {"label": "DB reads", "value": "4,713", "unit": "/s", "delta": "+2.5%", "good": false, "spark": [4580, 4602, 4590, 4655, 4700, 4713]},
  {"label": "Cache misses", "value": "111", "unit": "/s", "delta": "-49%", "good": true, "spark": [219, 219, 220, 180, 130, 111]},
  {"label": "Failed jobs", "value": "37", "delta": "+12", "good": false},
  {"label": "Retried this week", "value": "0", "delta": "no retries yet"}
]}
```

Stat tiles and sparklines checked on the tablet: readable at every text size.

## Comparing categories

```chart
{"type": "bar", "title": "Reads per second by caller", "unit": "/s",
 "labels": ["Health checks", "Search API", "Billing worker", "Nightly export"],
 "series": [{"name": "Today", "values": [1450, 219, 640, 88]},
            {"name": "With caching", "values": [483, 111, 213, 88]}]}
```

## A trend over time

```chart
{"type": "line", "title": "p95 request latency", "unit": "ms",
 "x": ["Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun"],
 "series": [{"name": "eu-west", "values": [410, 395, 430, 520, 480, 300, 290]},
            {"name": "us-east", "values": [350, 360, 340, 380, 400, 310, 305]}]}
```

## A diagram as an image

SVG next to the doc is rasterised by `reader push`, so a drawn diagram stays sharp.

![How a comment travels](flow.svg)

## A diagram as text

Monospace blocks shrink to fit their widest line, down to a floor, so keep them under 80 columns.

```
tablet ──▶ outbox ──iroh──▶ hub ──▶ Claude session
                              ◀── reply / push ──
```

## Exact values

| Region | Hosts | Failed jobs | Oldest |
|---|---:|---:|---|
| eu-west | 212 | 21 | 9 days |
| us-east | 188 | 12 | 4 days |
| asia-se | 64 | 4 | 2 days |

## Folded detail

The failed-job counts come from one query over the job log; open it to check the filter.

<details>
<summary>Failed jobs by region, full query</summary>

```sql
SELECT region,
       count(DISTINCT host)            AS hosts,
       countIf(status = 'failed')      AS failed_jobs,
       dateDiff('day', min(ts), now()) AS oldest_days
FROM jobs.log
WHERE ts > now() - INTERVAL 14 DAY
GROUP BY region
ORDER BY failed_jobs DESC
```

</details>

## The palette

![Kaleido 3 palette swatch](palette.png)

Blue, orange, green and purple are the chart series in that order. Red marks a bad delta and redlines; grey is grid and secondary text.
