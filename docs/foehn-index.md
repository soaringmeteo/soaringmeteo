# Foehn index

**Experimental.** This document describes the logic and data flow of the soarWRF foehn index and its pressure gate.

**Coverage: Switzerland only.** The flow lines cover the Swiss valleys. While the layer is shown, the map greys out the areas outside Switzerland.

For each grid point and each hour, the index estimates how much the model surface wind looks like foehn flowing down a known foehn valley, provided that the pressure difference across the Alps drives foehn in that direction.

## Contents

1. [Overview](#1-overview)
2. [End-to-end data flow](#2-end-to-end-data-flow)
3. [Input: the foehn flow lines](#3-input-the-foehn-flow-lines)
4. [Cross-Alpine pressure difference](#4-cross-alpine-pressure-difference)
5. [Grid-point index](#5-grid-point-index)
6. [Per-valley hourly score](#6-per-valley-hourly-score)
7. [Backend outputs](#7-backend-outputs)
8. [Frontend](#8-frontend)
9. [Tuning parameters](#9-tuning-parameters)
10. [Tests](#10-tests)
11. [Limitations and known behaviour](#11-limitations-and-known-behaviour)
12. [File reference](#12-file-reference)

## 1. Overview

The index combines three ingredients:

1. **Geometry.** There are 83 digitised foehn flow lines in Switzerland and its surroundings: 65 south foehn lines and 18 north foehn lines. Each line runs in the direction in which the foehn flows.
2. **Wind.** Within 5 km of a flow line, the WRF 10 m wind is compared with the direction of the nearest line. A speed ramp filters out weak winds, and a direction gate filters out winds that deviate too much from the line.
3. **Pressure gate.** The mean-sea-level pressure (MSLP) difference between a point south of the Alps and a point north of them decides which foehn direction is plausible. It also scales the result: a line that contradicts the pressure difference gets an index of 0.

Two quantities are computed:

- **similarity**: how well the wind matches the flow line in speed and direction, between 0 and 1, without the pressure gate.
- **index**: the similarity multiplied by the pressure gate. This is the value shown on the map. The grid-point index is stored as an integer between 0 and 100.

In short:

```
index = ramp(|w|, 2, 6 m/s) × (1 − ramp(θ, 30°, 60°)) × [d ≤ 5 km] × ramp(|Δp|, 2, 6 hPa) × [line direction matches the sign of Δp]

ramp(x, a, b) = clamp((x − a) / (b − a), 0, 1)
```

Here `|w|` is the 10 m wind speed, `θ` the angle between the wind and the line, `d` the distance to the line, and `Δp` the cross-Alpine pressure difference. The parameters are heuristic and have not been calibrated against observations (see [section 11](#11-limitations-and-known-behaviour)).

The index is computed for WRF only, in both WRF zones: `alps-overview` (6 km, file `d02`) and `central-alps` (2 km, file `d03`).

## 2. End-to-end data flow

![Data flow from WRF NetCDF and the flow-line GeoJSON through the backend to the frontend map](foehn-index/data-flow.svg)

The backend and the frontend share a single GeoJSON file. The backend reads it from its classpath through the symlink `backend/common/src/main/resources/foehn-valleys.geojson`, and the frontend bundles it as a static asset.

`wrf/DataPipeline.processFile` runs once per WRF input file (zone) and goes through these steps:

1. `NetCdf.read` builds the forecast grid for all hours. Before reading the hours, it creates a `FoehnValleys.Grid` from the latitude/longitude of each cell, which precomputes the geometry (nearest flow lines of each cell, cells of each flow line, pressure reference cells). Then, for each hour, it computes the pressure difference, sets `Forecast.foehnIndex` while building each `Forecast`, and computes the per-valley scores from the finished grid of that hour. The scores are returned in `NetCdf.Result.foehnValleyScoresByHour`. The index is computed while the grid is built, so the grid is never copied.
2. `generateRasterImagesAndVectorTiles` writes the usual rasters plus `foehn-index`, because the WRF pipeline passes `Raster.wrfRasters`.
3. `generateLocationForecasts` writes the per-location JSON, with an `f` field wherever `foehnIndex` is defined.
4. `foehn-valleys.json` is written next to the other outputs of the zone.

## 3. Input: the foehn flow lines

The source file is `frontend/src/data/foehn-valleys.geojson`, a `FeatureCollection` of `LineString` features in WGS84 (longitude, latitude).

| Property | Used by | Meaning |
|---|---|---|
| `id` | backend, frontend | Stable identifier, for example `S18` or `N00`. It links each line to its score in `foehn-valleys.json`. |
| `foehn` | backend, frontend | `"south"` or `"north"`: the type of foehn the line represents. |
| `style` | frontend | `"solid"` (60 lines) or `"dotted"` (23 lines, where foehn is observed less often). Dotted lines are drawn dashed. The index treats both styles the same way. |
| `length_km`, `from_near`, `to_near` | none | Descriptive only. |

**Orientation matters.** Each line runs from its upstream end (tail) to its downstream end (arrow tip). A south foehn line therefore points roughly north, and a north foehn line points roughly south.

### 3.1 How the file was produced

The lines were digitised from the schematic map of the Swiss foehn valleys published by MeteoSwiss on its [Foehn page](https://www.meteosuisse.admin.ch/meteo/meteo-et-climat-de-a-a-z/foehn.html), and then adjusted by hand to follow the valleys more closely. Their positional accuracy is about 1–3 km.

### 3.2 Viewing the lines on a map

- **GitHub** renders `.geojson` files as an interactive map. Open [`frontend/src/data/foehn-valleys.geojson`](../frontend/src/data/foehn-valleys.geojson) in the repository browser.
- **[geojson.io](https://geojson.io)**: drag and drop the file onto the page. Clicking a line shows its properties.
- **QGIS**: *Layer → Add Layer → Add Vector Layer…*, then select the file. Add an OpenStreetMap or swisstopo base map (for example through the *QuickMapServices* plugin, or an XYZ tile layer) to check the lines against the valleys. To see the flow direction, use a line symbol with an arrow marker at the last vertex.
- **In SoaringMeteo**: run the frontend locally (see [`CONTRIBUTING.md`](../CONTRIBUTING.md)) and tick *Foehn valleys* in the layers menu.

### 3.3 Editing the lines

1. Open the file in QGIS (or geojson.io for small changes), toggle editing, and move, add or delete vertices.
2. **Keep the orientation**: the first vertex is the upstream end and the last vertex is the arrow tip. In QGIS, *Reverse Line* (Processing toolbox) fixes a line that was drawn the wrong way.
3. When adding a line, set `id` (`S..` for south foehn, `N..` for north foehn, never reusing an existing id), `foehn` and `style`. Do not rename existing ids, because they link the lines to their scores in `foehn-valleys.json`.
4. Export as GeoJSON in WGS84 (EPSG:4326), overwriting `frontend/src/data/foehn-valleys.geojson`. The backend picks it up automatically through the symlink.
5. Run `FoehnValleysTestSuite` (`sbt "common/testOnly org.soaringmeteo.FoehnValleysTestSuite"`) and update the expected line counts in the first test if you added or removed lines.

### 3.4 Densification (`densify`)

When `FoehnValleys` is first used, each line is turned into evenly spaced *samples*, about 1,200 in total:

- Each segment is cut into `ceil(length / 1.5 km)` pieces, and a sample is placed at the start of each piece.
- Each sample stores the **unit tangent** `(east, north)` of its segment. The east component is scaled by `cos(mean latitude)`, so that the direction is correct in kilometres rather than in degrees.
- The final point (the arrow tip) is added as an extra sample with the direction of the last segment, so the downstream end of the valley is scored too.
- Each sample also stores its valley id and its foehn direction.

![Densification of flow line S48: original vertices, samples every 1.5 km or less, and the tangent stored with each sample](foehn-index/densification.svg)

*Densification of the real line S48, computed with the same algorithm as `densify`. Each segment is split into equal pieces of at most 1.5 km, so the actual spacing differs slightly from one segment to the next. All samples of a segment share its tangent, so the direction changes in steps at the vertices. The tangents are drawn beside the samples so that they don't hide the line.*

### 3.5 Spatial index (`GeoBucketIndex`)

To keep the nearest-neighbour searches cheap, samples and grid cells are put into latitude/longitude buckets about 5 km wide (the corridor width). A query looks at its own bucket and the 8 buckets around it, which is guaranteed to include every item within the 5 km search radius. The bucket width in longitude is computed at the highest latitude present, so a bucket is never narrower than 5 km.

Distances use a local flat-earth approximation: 111.2 km per degree of latitude, with longitude degrees scaled by `cos(reference latitude)`. The reference latitude is the mean latitude of the grid.

## 4. Cross-Alpine pressure difference

The gate uses the classic Swiss foehn pressure difference between Lugano (46.00° N, 8.96° E), south of the Alps, and Zurich (47.38° N, 8.57° E), north of them. The same value applies to every grid point.

The calculation in `FoehnValleys.Grid` has two steps:

1. **Pick the cells around each reference point, once per run.** `pointsAround` collects the grid cells within 20 km of the point. If there are fewer than 3, the radius grows by 10 km at a time, up to 150 km. Only cells with MSLP > 0 in the first hour count, because the WRF post-processing writes 0 for MSLP above about 800 m. If no radius gives 3 cells, that point is unavailable.
2. **Compute the difference for each hour** (`pressureDifference`). `Δp = mean MSLP(Lugano cells) − mean MSLP(Zurich cells)`, in hPa, or `NaN` if either point is unavailable.

A positive Δp means that the pressure is higher on the south side, which drives south foehn. A negative Δp drives north foehn.

### 4.1 The gate

```
gate(Δp) = ramp(|Δp|, 2 hPa, 6 hPa)        (0 if Δp is NaN)

pressureGatedIndex(similarity, direction, Δp) =
    similarity × gate(Δp)   if (direction = south and Δp > 0) or (direction = north and Δp < 0)
    0                       otherwise (wrong sign, Δp = 0, or NaN)
```

Below 2 hPa the gate is 0, and from 6 hPa upwards it is 1. In between it rises linearly; at 4 hPa, for example, it is 0.5.

## 5. Grid-point index

Once per run, for each grid cell, `nearestTemplates` finds the nearest south line sample and the nearest north line sample within 5 km (the corridor). Either one may be missing.

Then, for each hour and each cell:

1. **Choose a line** (`chooseTemplate`):
   - If Δp > 0, prefer the south sample and fall back to the north one.
   - If Δp < 0, prefer the north sample and fall back to the south one.
   - If Δp is 0 or NaN, take the closer of the two.
   - If there is no sample within 5 km, the cell is outside every corridor and gets no `foehnIndex`: the raster is transparent there and the popup says "No foehn valley nearby".
2. **Similarity** (`windSimilarity`). Let `(u, v)` be the 10 m wind and `(e, n)` the unit tangent of the line:
   ```
   |w|        = √(u² + v²)                  (wind speed, m/s)
   cos θ      = (u·e + v·n) / |w|            (θ = angle between the wind and the line)
   similarity = ramp(|w|, 2 m/s, 6 m/s) × (1 − ramp(θ, 30°, 60°))
   ```
   The speed ramp is 0 up to 2 m/s and 1 from 6 m/s, so weak winds and calm give 0. The direction gate is 1 up to 30°, falls linearly to 0 at 60°, and stays 0 beyond, so crosswinds and winds blowing up the valley give 0. Speed and direction are separate factors, each with its own thresholds.
3. **Corridor.** Every cell within 5 km of a line gets the full similarity; there is no further weighting by distance.
4. **Index**: `pressureGatedIndex(similarity, direction of the chosen line, Δp)`, rounded to an integer between 0 and 100 and stored in `Forecast.foehnIndex`.

![Geometry of the grid-point similarity: nearest sample, distance d, line tangent t, wind w and the angle θ between them](foehn-index/grid-point-geometry.svg)

*The quantities used at one grid cell: the nearest sample of the chosen line, the distance* d *to it, the line tangent* t *at that sample, the 10 m wind* w*, and the angle* θ *between them. The example on the right follows the steps above.*

Each of the three factors of the index ranges from 0 to 1:

| Wind-speed ramp | Direction gate | Pressure gate |
|---|---|---|
| ![Wind-speed ramp](foehn-index/speed-ramp.svg) | ![Direction gate](foehn-index/direction-gate.svg) | ![Pressure gate](foehn-index/pressure-gate.svg) |

The speed ramp and the direction gate give the similarity inside the 5 km corridor. The pressure gate ([section 4.1](#41-the-gate)) then turns the similarity into the index.

> **Why fall back to a line of the other direction?** When south foehn is expected but only a north foehn line is nearby, the cell still uses that line, and its index stays 0. Without the fallback the cell would have no value at all, and could not be told apart from a cell that is far from every valley.

## 6. Per-valley hourly score

The score of each flow line drives the line overlay on the map.

1. **Matching cells, once per run.** Each sample of the line is matched to its nearest grid cell within 5 km (`nearestGridCell`). Lines with no matching cell are outside the domain and are left out of `foehn-valleys.json`.
2. **Score for each hour** (`scoreValley`):
   ```
   similarity = mean over the matched samples of ramp(|w|, 2, 6 m/s) × (1 − ramp(θ, 30°, 60°)) at their cell
   index      = pressureGatedIndex(similarity, direction of the line, Δp)
   ```

Each sample is compared with the wind in its nearest cell.

## 7. Backend outputs

All files are written under `<output>/7/wrf/<init>/<zone>/`, where 7 is the current forecast format version.

### 7.1 Raster `foehn-index/<hour>.png`

This is an RGBA PNG of the grid-point index. It is defined in `Raster.wrfRasters`, which is `gfsRasters` plus this raster, so the GFS pipeline doesn't produce it. Cells without `foehnIndex` are encoded as 0. Each colour applies to the values below its upper bound:

| Index | Colour |
|---|---|
| 0–20 | transparent |
| 20–40 | `#fcae91` |
| 40–60 | `#fb6a4a` |
| 60–80 | `#de2d26` |
| 80–100 | `#a50f15` |

The legend in `frontend/src/layers/FoehnIndex.tsx` must use the same colours.

### 7.2 Per-location JSON: the `f` field

The field is added to each hour of the location forecast files (`locations/*.json`), only where the cell has a `foehnIndex`:

```
"f": 60    // foehn index, between 0 and 100
```

### 7.3 `foehn-valleys.json`

There is one file per zone and run, covering all hours. `hours[n]` is the hour offset `n`, the same as in the raster file names.

```
{
  "valleys": [
    {
      "id": "S18",
      "foehn": "south",
      "hours": [
        { "s": 712, "i": 712, "dp": 58 },   // s, i in per mille; dp in tenths of hPa (5.8 hPa)
        ...
      ]
    },
    ...
  ]
}
```

Only lines with at least one sample within 5 km of the zone's grid are listed.

## 8. Frontend

### 8.1 Layer

`foehnIndexLayer` in `src/layers/FoehnIndex.tsx`:

- Key and raster path `foehn-index`, registered in `Layers.tsx`. Its name in the menu is "Foehn (experimental)".
- The map key is a colour scale from 20 to 100 that uses the backend colours.
- When you click the map, the popup shows the foehn index (0–100, deliberately shown without a percent sign so that it is not read as a probability), parsed from `f` into `DetailedForecast.foehnIndex`.
- The layer button appears in the overlay menu only when soarWRF is selected (`LayersSelector.tsx`).
- The raster is shown like the other primary layers: the PNG of the current hour, at the default overlay opacity of 0.35.
- While the layer is shown, `App.tsx` calls `mapHooks.setSwitzerlandMaskVisible(true)`. `Map.ts` then draws a grey mask over everything outside the Swiss border, between the raster and the flow lines. The border comes from `src/data/switzerland.geojson` and is loaded on first use. It is the [Geofabrik extract boundary of Switzerland](https://download.geofabrik.de/europe/switzerland/switzerland.geojson) (© OpenStreetMap contributors, ODbL), derived from OSM like the base map, and wrapped in a `FeatureCollection`. To update it, download that file again and wrap its single polygon the same way.

### 8.2 Flow-line overlay

The *Foehn valleys* checkbox in the layers menu shows or hides the lines over any layer and for both models. It is off by default, and the browser remembers the setting (`foehn-valleys-shown` in local storage, `State.foehnValleysShown`). It works as follows:

1. `App.tsx` creates a resource whose URL is `urlOfFoehnValleys(zone)` when the lines are shown, the foehn layer is the active primary layer, and the model is soarWRF. Otherwise the URL is `undefined`. `fetchFoehnValleys` returns `undefined` when the request fails, for example for runs produced before this feature.
2. An effect calls `mapHooks.setFoehnValleyScores` with:
   - `undefined` when the checkbox is off, which hides the lines;
   - the scores of the current hour (`foehnValleyScores`) when they are available;
   - an empty map otherwise, so that the lines are drawn without a score.

   Changing the hour only re-applies the scores; it doesn't fetch the file again.
3. `Map.ts` loads the bundled GeoJSON on first use only. It sets the `foehnIndex` property of each feature and refreshes the layer. Passing `undefined` hides the layer. The line layer sits above the raster and below the wind barbs.

`foehnValleyStyle` draws each line:

| Aspect | With a score (index 0–1) | Without a score |
|---|---|---|
| Colour | `#d7261e` for south foehn, `#2c3fb0` for north foehn, with a white halo | same |
| Width | `1.5 + 5.5 × index` px | 2.5 px |
| Opacity | `0.25 + 0.75 × index` | 1 |
| Dash | dashed (6 px on, 6 px off) for `style = "dotted"` | same |
| Arrow at the tip | triangle, radius `4 + 3 × index` | triangle, radius 7 |

## 9. Tuning parameters

All of these are constants in `FoehnValleys.scala`:

| Constant | Value | Role |
|---|---|---|
| `corridorKm` | 5 km | Corridor around each line: search radius for lines around a cell and for cells around a sample. Also the bucket size of the spatial index. |
| `sampleSpacingKm` | 1.5 km | Densification step of the flow lines. |
| `speedMinMps` / `speedFullMps` | 2 / 6 m/s | Wind-speed ramp: 0 up to 2 m/s, 1 from 6 m/s. |
| `directionFullDeg` / `directionZeroDeg` | 30° / 60° | Direction gate: 1 up to 30° between the wind and the line, 0 from 60°. |
| `pressureMinHPa` / `pressureFullHPa` | 2 / 6 hPa | Ramp of the pressure gate on \|Δp\|. |
| `lugano`, `zurich` | 46.00° N 8.96° E, 47.38° N 8.57° E | Pressure reference points ([section 4](#4-cross-alpine-pressure-difference)). |

## 10. Tests

`backend/common/src/test/scala/org/soaringmeteo/FoehnValleysTestSuite.scala` contains 10 tests.

**Unit tests of the building blocks:**

- The GeoJSON loads with 83 lines (65 south, 18 north), and every sample has a valley id.
- Densified south lines point north, and north lines point south.
- The similarity combines the speed ramp and the direction gate. It is 1 at 10 m/s within 30° of the line; 0.5 at 4 m/s along the line, and at 10 m/s with a 45° angle; 0.25 at 4 m/s with a 45° angle. It is 0 at 2 m/s, at 60°, for a 15 m/s crosswind at 80°, for an opposite wind, and for calm.
- The line choice follows the sign of Δp, with a fallback to the other direction.
- The gate zeroes a line whose direction contradicts Δp, and also zeroes it when Δp is NaN.
- The JSON encoding of `foehn-valleys.json` uses per mille and tenths of hPa.

**End-to-end tests of `FoehnValleys.Grid`**, on a synthetic 15 × 33 grid over Lugano–Zurich (8.4–9.1° E, 45.9–47.5° N) with a uniform northward wind of 10 m/s:

- MSLP of 1010 hPa in the south and 1004 hPa in the north: Δp is exactly +6 hPa, the index of south valleys equals their similarity, and north valleys get 0.
- Reversed pressure: the index of south valleys is 0 while their similarity stays above 0, and every grid-point index is 0.
- Δp of +4 hPa: the index is reduced but not zero.
- MSLP of 0 everywhere (no data): Δp is NaN and every index is 0.

## 11. Limitations and known behaviour

- **A single pressure difference.** Every valley uses Lugano–Zurich, which fits central Switzerland best. Valleys in the far west (Valais) or east (Engadine) can have a somewhat different cross-Alpine gradient.
- **MSLP coverage.** The WRF post-processing sets MSLP to 0 above about 800 m. If no valid cells exist near a reference point, Δp becomes NaN and every index is 0.
- **Surface wind only.** The index uses the 10 m wind. It doesn't consider stability, dryness, crest-level wind or descent.
- **Line accuracy.** The digitised lines are accurate to about 1–3 km. The 5 km corridor absorbs that, but small side valleys can be missed or confused.
- **Sharp corridor edge.** The index drops from its full value to 0 at 5 km from a line, so the map shows clear-cut valley strips.
- **Direction tolerance.** Winds more than 60° off the line direction give 0. Where a digitised line deviates from the valley axis of the model (because of the coarse grid or the accuracy of the line), real foehn can be missed.
- **Heuristic parameters.** The corridor width and the three ramps are educated guesses and have not been calibrated. A natural next step is to tune them against the MeteoSwiss foehn index at valley stations (Dürr 2008) over past runs.
- **WRF only.** If the user selects the layer with soarWRF and then switches to GFS, the layer stays selected but there is no raster to show.
- **Older runs.** Runs produced before this feature have no `f` field and no `foehn-valleys.json`. The popup then shows "No foehn valley nearby", and the lines are drawn without a score.
- **Translations.** The new texts exist only in `messages/en.json`.

## 12. File reference

| File | Content |
|---|---|
| `frontend/src/data/foehn-valleys.geojson` | Flow lines, the single source for both the backend and the frontend. |
| `backend/common/src/main/resources/foehn-valleys.geojson` | Symlink to the file above, for the backend classpath. |
| `backend/common/.../FoehnValleys.scala` | Loading, densification, pressure difference, grid-point index, per-valley scores, JSON. |
| `backend/common/.../Forecast.scala` | The `foehnIndex` field. |
| `backend/common/.../LocationForecasts.scala` | The `f` field of the location JSON. |
| `backend/common/.../out/Raster.scala` | `wrfRasters`, including `foehn-index`. |
| `backend/wrf/.../NetCdf.scala` | Creates the `FoehnValleys.Grid`, sets `Forecast.foehnIndex`, and returns the per-valley scores in `Result`. |
| `backend/wrf/.../DataPipeline.scala` | Writes `foehn-valleys.json`. |
| `backend/common/src/test/.../FoehnValleysTestSuite.scala` | Tests ([section 10](#10-tests)). |
| `frontend/src/layers/FoehnIndex.tsx` | Layer definition: legend, popup, help. |
| `frontend/src/data/FoehnValleys.ts` | Type, fetching and per-hour scores of `foehn-valleys.json`. |
| `frontend/src/data/LocationForecasts.ts` | Parsing of `f` into `foehnIndex`. |
| `frontend/src/data/ForecastMetadata.ts` | `urlOfFoehnValleys`. |
| `frontend/src/map/Map.ts`, `foehnValleyStyle.ts` | Line layer, `setFoehnValleyScores`, line style. |
| `frontend/src/App.tsx` | Fetches the scores and updates the lines when the hour changes. |
| `frontend/src/LayersSelector.tsx`, `layers/Layers.tsx` | Menu button (WRF only), *Foehn valleys* checkbox, and layer registry. |
| `frontend/messages/en.json` | Texts of the layer, popup and help. |
| `docs/foehn-index/*.svg` | Figures of this document. |
