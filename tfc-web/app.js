// Fare-aware accessibility: web interface for TfC's engine service. Plain JavaScript, no build step.
import { contours } from "https://cdn.jsdelivr.net/npm/d3-contour@4/+esm";

const API = "";                        // same origin as the engine service
const NO_LIMIT = 100000000;            // fare cap standing for "no fare limit", in minor units
const $ = (id) => document.getElementById(id);

const state = {
  cities: [], city: null, origin: null, result: null, caps: [], lastMillis: null, request: null, running: false,
  destination: null, routes: null, routesToken: 0,
};

// ---------------------------------------------------------------- map

const map = new maplibregl.Map({
  container: "map",
  style: "https://basemaps.cartocdn.com/gl/positron-gl-style/style.json",
  center: [0, 20], zoom: 1.5,
});
map.addControl(new maplibregl.NavigationControl({ showCompass: false }), "top-right");
map.addControl(new maplibregl.ScaleControl({ unit: "metric" }), "bottom-right");
const marker = new maplibregl.Marker({ color: "#1441BC", draggable: true });
marker.on("dragend", () => setOrigin(marker.getLngLat()));
const destinationMarker = new maplibregl.Marker({ color: "#ED7D2D" });
const popup = new maplibregl.Popup({ closeButton: false, closeOnClick: false, offset: 8 });

map.on("load", () => {
  const empty = { type: "FeatureCollection", features: [] };
  map.addSource("bounds", { type: "geojson", data: empty });
  map.addLayer({ id: "bounds", type: "line", source: "bounds",
    paint: { "line-color": "#A4A4A4", "line-width": 1, "line-dasharray": [3, 3] } });
  // Every budget as a light fill: higher budgets reach further and contain lower ones, so the shading deepens
  // towards the areas reachable on smaller budgets. The selected budget is filled and outlined.
  map.addSource("budgets", { type: "geojson", data: empty });
  map.addSource("selected", { type: "geojson", data: empty });
  map.addLayer({ id: "budgets-fill", type: "fill", source: "budgets",
    paint: { "fill-color": "#FAAF65", "fill-opacity": 0.22 } });
  map.addLayer({ id: "selected-fill", type: "fill", source: "selected",
    paint: { "fill-color": "#EE7D2F", "fill-opacity": 0.35 } });
  map.addLayer({ id: "selected-line", type: "line", source: "selected",
    paint: { "line-color": "#ED7D2D", "line-width": 2 } });
  // With the comparison: the area reached only thanks to hail-and-ride.
  map.addSource("gained", { type: "geojson", data: empty });
  map.addLayer({ id: "gained-fill", type: "fill", source: "gained",
    paint: { "fill-color": "#4671B7", "fill-opacity": 0.55 } });
  map.addLayer({ id: "gained-line", type: "line", source: "gained",
    paint: { "line-color": "#2D4EA2", "line-width": 1 } });
  // The route option being shown: walks dashed grey, rides in strong orange, boarding and alighting places as blue
  // stops.
  map.addSource("route", { type: "geojson", data: empty });
  map.addLayer({ id: "route-walk", type: "line", source: "route", filter: ["==", ["get", "type"], "walk"],
    paint: { "line-color": "#1441BC", "line-width": 2.5, "line-dasharray": [1, 1.5] } });
  map.addLayer({ id: "route-ride-casing", type: "line", source: "route", filter: ["==", ["get", "type"], "ride"],
    layout: { "line-cap": "round", "line-join": "round" }, paint: { "line-color": "#595959", "line-width": 7 } });
  map.addLayer({ id: "route-ride", type: "line", source: "route", filter: ["==", ["get", "type"], "ride"],
    layout: { "line-cap": "round", "line-join": "round" }, paint: { "line-color": "#ED7D2D", "line-width": 4 } });
  map.addLayer({ id: "route-stops", type: "circle", source: "route", filter: ["==", ["get", "type"], "stop"],
    paint: { "circle-radius": 5, "circle-color": "#1441BC", "circle-stroke-color": "#FFFFFF", "circle-stroke-width": 2 } });
  loadCities();
});

map.on("click", (e) => {
  const mode = document.querySelector("input[name=mode]:checked").value;
  if (!state.result || mode === "origin") setOrigin(e.lngLat);
  else setDestination(e.lngLat);
});
map.on("mousemove", (e) => showCell(e.lngLat));
map.on("mouseout", () => { popup.remove(); });

// ---------------------------------------------------------------- cities

async function loadCities (selectId) {
  try {
    const response = await fetch(API + "/cities");
    state.cities = await response.json();
  } catch (e) {
    showError("Cannot reach the engine service: " + e.message);
    return;
  }
  const keep = selectId || state.city?.id || state.cities[0]?.id;
  const select = $("city");
  select.innerHTML = "";
  for (const c of state.cities) {
    const option = document.createElement("option");
    option.value = c.id;
    const status = c.update ? " (being rebuilt…)"
      : c.status === "READY" ? "" : c.status === "FAILED" ? " (failed)" : " (being built…)";
    option.textContent = (c.name || c.id) + status;
    select.appendChild(option);
  }
  select.value = keep;
  selectCity(select.value);
  // Keep checking while any network is being built or loaded.
  clearTimeout(loadCities.timer);
  if (state.cities.some((c) => c.update || !["READY", "FAILED"].includes(c.status))) {
    loadCities.timer = setTimeout(() => loadCities(), 5000);
  }
}

function selectCity (id) {
  const city = state.cities.find((c) => c.id === id);
  const changed = state.city?.id !== city?.id;
  state.city = city;
  if (!city) return;
  if (changed) {
    $("date").value = city.defaultDate || "";
    clearResult();
    suggestBudgets(city);
  } else if (!$("date").value && city.defaultDate) {
    $("date").value = city.defaultDate;            // known once a new network is built
    suggestBudgets(city);
  }
  document.querySelectorAll(".currency").forEach((e) => (e.textContent = city.currency || "the fares' currency"));
  $("remove-network").hidden = !city.added;
  $("edit-network").hidden = !city.added;
  const ready = city.status === "READY";
  $("fare-coverage").innerHTML = ready ? streetCoverage(city) + fareCoverage(city) : "";
  listHailAndRideFeeds(city);
  updateSummaries();
  const feeds = Object.keys(city.inputs || {}).join(", ");
  if (ready) {
    $("city-status").textContent = `${city.stops.toLocaleString("en-GB")} stops and hail-and-ride points`
      + `${feeds ? " from " + feeds : ""}.`
      + (city.update ? " Rebuilding with your changes; this version is used until the new one is ready." : "");
    if (city.updateError) $("fare-coverage").insertAdjacentHTML("afterbegin",
      `<p class="warning">${escapeHtml(city.updateError)}</p>`);
  } else if (city.status === "FAILED") {
    $("city-status").textContent = "This network could not be built: " + (city.error || "unknown error");
  } else {
    $("city-status").textContent = city.status === "BUILDING"
      ? "Building this network from its files; it will be ready in a few minutes."
      : "Loading this network; it will be ready shortly.";
  }
  $("about").innerHTML = ready ? aboutText(city) : "";
  updateRunButton();
  if (!ready) return;
  const [w, s, e, n] = city.bounds;
  map.getSource("bounds").setData({ type: "Feature", geometry: { type: "Polygon",
    coordinates: [[[w, s], [e, s], [e, n], [w, n], [w, s]]] } });
  if (changed || !state.origin) map.fitBounds([[w, s], [e, n]], { padding: 20, duration: 0 });
}
$("city").addEventListener("change", (e) => selectCity(e.target.value));

function clearResult () {
  state.result = null;
  state.origin = null;
  state.destination = null;
  fitNext = true;
  marker.remove();
  destinationMarker.remove();
  $("view").hidden = true;
  $("routes").hidden = true;
  $("mode").hidden = true;
  if (map.getSource("selected")) {
    const empty = { type: "FeatureCollection", features: [] };
    for (const id of ["selected", "budgets", "route", "gained"]) map.getSource(id).setData(empty);
    emphasiseRoute(false);
  }
}

function aboutText (city, provenance) {
  const lines = [];
  lines.push("Basemap © OpenStreetMap contributors © CARTO. Routing: R5 by Conveyal, extended by TfC.");
  return lines.map((l) => `<p>${l}</p>`).join("");
}

// ---------------------------------------------------------------- requests

function setOrigin (lngLat) {
  state.origin = { lat: lngLat.lat, lon: lngLat.lng };
  marker.setLngLat(lngLat).addTo(map);
  run();
}

function readCaps () {
  const text = $("budgets").value.trim();
  if (!text) return [];
  const caps = text.split(/[,;\s]+/).filter(Boolean).map((t) => Math.round(parseFloat(t) * 100));
  if (caps.some((c) => !Number.isFinite(c) || c < 0)) throw new Error("Budgets must be numbers, such as 10, 15, 20.");
  if ($("no-limit").checked) caps.push(NO_LIMIT);
  return [...new Set(caps)].sort((a, b) => a - b);
}

function updateRunButton () {
  const b = $("run");
  b.disabled = !state.origin || state.running || state.city?.status !== "READY";
  b.textContent = state.running ? "Calculating…" : state.origin ? "Recalculate"
    : "Click the map to choose a starting point";
}
$("run").addEventListener("click", run);

async function run () {
  if (!state.origin || !state.city || state.running) return;
  let caps;
  try { caps = readCaps(); } catch (e) { showError(e.message); return; }
  hideError();
  const request = {
    city: state.city.id, lat: state.origin.lat, lon: state.origin.lon, date: $("date").value,
    fromTime: $("from").value, toTime: $("to").value, maxTripMinutes: +$("max-trip").value,
    fareCaps: caps,
  };
  if (caps.length) request.samples = +$("samples").value;
  const hailFeeds = Object.keys(state.city.hailAndRideRoutes || {});
  if (hailFeeds.length) {
    request.hailAndRideOff = [...document.querySelectorAll("#hail-feeds input")]
      .filter((box) => !box.checked).map((box) => box.value);
    // Comparing is pointless when hail-and-ride is already off everywhere.
    request.compareWithoutHailAndRide = $("hail-compare").checked
      && request.hailAndRideOff.length < hailFeeds.length;
  }
  state.running = true;
  updateRunButton();
  const stopProgress = startProgress(request);
  try {
    const response = await fetch(API + "/isochrone", {
      method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify(request),
    });
    const body = await response.json();
    if (!response.ok) throw new Error(body.error || response.statusText);
    state.result = body;
    state.request = request;
    state.caps = body.results.map((r) => r.fareCap);
    state.lastSingleMillis = body.computeMillis / (body.withoutHailAndRide ? 2 : 1);
    showResult();
    $("mode").hidden = false;
    if (state.destination) explainRoutes();
  } catch (e) {
    showError(e.message);
  } finally {
    stopProgress();
    state.running = false;
    updateRunButton();
  }
}

// The service does not report progress, so the bar follows the time the last request took (or a guess).
function startProgress (request) {
  const single = state.lastSingleMillis || (request.fareCaps.length ? 6000 * (request.samples / 5) : 7000);
  const expected = single * (request.compareWithoutHailAndRide ? 2 : 1);
  const start = performance.now();
  $("progress").hidden = false;
  const tick = () => {
    const elapsed = performance.now() - start;
    const fraction = 1 - Math.exp(-elapsed / expected);       // approaches the end without reaching it
    $("progress").querySelector(".fill").style.width = `${Math.round(fraction * 100)}%`;
    $("progress-text").textContent = `${(elapsed / 1000).toFixed(0)} s (usually about ${Math.round(expected / 1000)} s)`;
  };
  tick();
  const timer = setInterval(tick, 250);
  return () => { clearInterval(timer); $("progress").hidden = true; };
}

// ---------------------------------------------------------------- results

function showResult () {
  const r = state.result;
  $("view").hidden = false;
  const cutoff = $("cutoff");
  cutoff.max = r.request.maxTripMinutes;
  if (+cutoff.value > +cutoff.max) cutoff.value = cutoff.max;
  const budget = $("budget");
  budget.max = state.caps.length - 1;
  if (+budget.value > +budget.max) budget.value = budget.max;
  budget.disabled = state.caps.length < 2;
  $("about").innerHTML = aboutText(state.city, r.provenance);
  const off = r.request.hailAndRideOff || [];
  const hail = !Object.keys(state.city.hailAndRideRoutes || {}).length ? ""
    : off.length ? ` Hail-and-ride switched off for ${off.join(", ")}.` : " Hail-and-ride on.";
  $("computed").textContent = `Calculated in ${(r.computeMillis / 1000).toFixed(1)} s from ${r.request.samples}`
    + ` departure times between ${r.request.fromTime} and ${r.request.toTime} on ${r.request.date}.${hail}`
    + (r.withoutHailAndRide ? " Compared with no hail-and-ride." : "");
  $("hail-legend").hidden = !r.withoutHailAndRide;
  $("stats-without").hidden = !r.withoutHailAndRide;
  redraw();
  if (fitNext) {
    // Zoom to everything reached within the longest trip on the highest budget.
    const last = r.results[r.results.length - 1];
    const all = isochrone(last.travelTimes[0], r.grid, r.request.maxTripMinutes, last.fareCap, 0);
    const b = bbox(all.geometry.coordinates);
    if (b) map.fitBounds(b, { padding: 40, maxZoom: 13 });
    fitNext = false;
  }
}

let fitNext = true;
function bbox (multiPolygon) {
  let w = Infinity, s = Infinity, e = -Infinity, n = -Infinity;
  for (const polygon of multiPolygon) for (const [x, y] of polygon[0]) {
    w = Math.min(w, x); e = Math.max(e, x); s = Math.min(s, y); n = Math.max(n, y);
  }
  return Number.isFinite(w) ? [[w, s], [e, n]] : null;
}

$("cutoff").addEventListener("input", redraw);
$("budget").addEventListener("input", redraw);
$("budget").addEventListener("change", () => { if (state.destination) explainRoutes(); });
$("show-others").addEventListener("change", redraw);

function redraw () {
  const r = state.result;
  if (!r) return;
  const cutoff = +$("cutoff").value;
  const selected = +$("budget").value;
  $("cutoff-label").textContent = cutoff;
  $("budget-label").textContent = capLabel(state.caps[selected]);

  const features = r.results.map((res, i) => isochrone(res.travelTimes[0], r.grid, cutoff, res.fareCap, i));
  const without = r.withoutHailAndRide?.results;
  // With the comparison, the selected budget shows in two parts that do not overlap: orange for what is reached
  // without hail-and-ride, blue for what hail-and-ride adds.
  const selectedFeature = without
    ? isochrone(without[selected].travelTimes[0], r.grid, cutoff, state.caps[selected], selected)
    : features[selected];
  map.getSource("selected").setData({ type: "FeatureCollection", features: [selectedFeature] });
  // The other budgets are shaded on the same basis as the selected one: without hail-and-ride when comparing.
  const shaded = without
    ? without.map((res, i) => isochrone(res.travelTimes[0], r.grid, cutoff, res.fareCap, i)) : features;
  const others = $("show-others").checked ? shaded.filter((_, i) => i !== selected) : [];
  map.getSource("budgets").setData({ type: "FeatureCollection", features: others });

  const empty = { type: "FeatureCollection", features: [] };
  map.getSource("gained").setData(without ? { type: "FeatureCollection",
    features: [gainedArea(r.results[selected].travelTimes[0], without[selected].travelTimes[0], r.grid, cutoff)] }
    : empty);

  const areas = r.results.map((res) => areaReached(res.travelTimes[0], r.grid, cutoff));
  const areasWithout = without ? without.map((res) => areaReached(res.travelTimes[0], r.grid, cutoff)) : null;
  const largest = Math.max(...areas, 1);
  const tbody = $("stats").querySelector("tbody");
  tbody.innerHTML = "";
  areas.forEach((a, i) => {
    const tr = document.createElement("tr");
    if (i === selected) tr.className = "selected";
    const km2 = (v) => `${v.toLocaleString("en-GB", { maximumFractionDigits: 0 })} km²`;
    let withoutCell = "";
    if (areasWithout) {
      const b = areasWithout[i];
      const gain = b > 0 ? `+${Math.round(100 * (a - b) / b)}%` : a > 0 ? "all" : "";
      withoutCell = `<td>${km2(b)} <span class="gain">${gain}</span></td>`;
    }
    tr.innerHTML = `<td>${capLabel(state.caps[i])}</td><td>${km2(a)}</td>${withoutCell}`
      + `<td class="barcell"><div class="minibar" style="width:${(100 * a / largest).toFixed(1)}%"></div></td>`;
    tr.addEventListener("click", () => {
      $("budget").value = i;
      redraw();
      if (state.destination) explainRoutes();
    });
    tbody.appendChild(tr);
  });
}

// Contours of travel time at the cutoff, from the grid of minutes (-1 where unreached), as a GeoJSON feature.
function isochrone (minutes, grid, cutoff, fareCap, index) {
  // d3-contour draws the area at or above a threshold, so negate the times; unreached cells get a very low value.
  const values = new Float64Array(minutes.length);
  for (let i = 0; i < minutes.length; i++) values[i] = minutes[i] < 0 ? -1e6 : -minutes[i];
  const [contour] = contours().size([grid.width, grid.height]).thresholds([-cutoff - 0.5])(values);
  const coordinates = contour.coordinates.map((polygon) => polygon.map((ring) =>
    ring.map(([x, y]) => [pixelToLon(grid.west + x, grid.zoom), pixelToLat(grid.north + y, grid.zoom)])));
  return { type: "Feature", geometry: { type: "MultiPolygon", coordinates },
    properties: { cutoffMinutes: cutoff, fareCap: fareCap ?? null, label: capLabel(fareCap), index } };
}

// The area reached within the cutoff with hail-and-ride but not without it, as one GeoJSON feature. It is contoured
// from both travel times the way the isochrones are (at cutoff + 0.5, unreached as very far), so it meets the orange
// area reached without hail-and-ride exactly, without gaps or overlaps.
function gainedArea (withTimes, withoutTimes, grid, cutoff) {
  const level = cutoff + 0.5;
  const values = new Float64Array(withTimes.length);
  for (let i = 0; i < values.length; i++) {
    const a = withTimes[i] < 0 ? 1e6 : withTimes[i];
    const b = withoutTimes[i] < 0 ? 1e6 : withoutTimes[i];
    values[i] = Math.min(level - a, b - level);        // positive inside the area reached only with hail-and-ride
  }
  const [contour] = contours().size([grid.width, grid.height]).thresholds([0])(values);
  const coordinates = contour.coordinates.map((polygon) => polygon.map((ring) =>
    ring.map(([x, y]) => [pixelToLon(grid.west + x, grid.zoom), pixelToLat(grid.north + y, grid.zoom)])));
  return { type: "Feature", geometry: { type: "MultiPolygon", coordinates }, properties: { gainedWithHailAndRide: true } };
}

function areaReached (minutes, grid, cutoff) {
  const metresPerPixel = 40075016.686 / (256 * 2 ** grid.zoom);
  let km2 = 0;
  for (let y = 0; y < grid.height; y++) {
    const lat = pixelToLat(grid.north + y + 0.5, grid.zoom);
    const cell = (metresPerPixel * Math.cos(lat * Math.PI / 180)) ** 2 / 1e6;
    for (let x = 0; x < grid.width; x++) {
      const t = minutes[y * grid.width + x];
      if (t >= 0 && t <= cutoff) km2 += cell;
    }
  }
  return km2;
}

function showCell (lngLat) {
  const r = state.result;
  if (!r || state.running) return;
  const g = r.grid;
  const x = Math.floor(lonToPixel(lngLat.lng, g.zoom) - g.west);
  const y = Math.floor(latToPixel(lngLat.lat, g.zoom) - g.north);
  if (x < 0 || y < 0 || x >= g.width || y >= g.height) { popup.remove(); return; }
  const cell = y * g.width + x;
  const time = (t) => t < 0 ? "not reached" : t + " min";
  const without = r.withoutHailAndRide?.results;
  const rows = r.results.map((res, i) => `${capLabel(res.fareCap)}: ${time(res.travelTimes[0][cell])}`
    + (without ? ` (${time(without[i].travelTimes[0][cell])} without hail-and-ride)` : ""));
  popup.setLngLat(lngLat).setHTML(rows.join("<br>")).addTo(map);
}

$("download").addEventListener("click", () => {
  const r = state.result;
  if (!r) return;
  const cutoff = +$("cutoff").value;
  const features = r.results.map((res, i) => isochrone(res.travelTimes[0], r.grid, cutoff, res.fareCap, i));
  (r.withoutHailAndRide?.results || []).forEach((res, i) => {
    const f = isochrone(res.travelTimes[0], r.grid, cutoff, res.fareCap, i);
    f.properties.withoutHailAndRide = true;
    features.push(f);
  });
  const collection = { type: "FeatureCollection", features,
    properties: { origin: state.origin, request: r.request, provenance: r.provenance } };
  const blob = new Blob([JSON.stringify(collection)], { type: "application/geo+json" });
  const a = document.createElement("a");
  a.href = URL.createObjectURL(blob);
  a.download = `isochrones_${r.city}_${cutoff}min.geojson`;
  a.click();
  URL.revokeObjectURL(a.href);
});

// ---------------------------------------------------------------- routes

function setDestination (lngLat) {
  state.destination = { lat: lngLat.lat, lon: lngLat.lng };
  destinationMarker.setLngLat(lngLat).addTo(map);
  explainRoutes();
}

/** Ask for the route options to the destination within the selected budget, with the trip settings of the result. */
async function explainRoutes () {
  const r = state.result;
  if (!r || !state.destination) return;
  const cap = state.caps[+$("budget").value];
  const request = {
    city: r.request.city, fromLat: state.origin.lat, fromLon: state.origin.lon,
    toLat: state.destination.lat, toLon: state.destination.lon, date: r.request.date,
    fromTime: r.request.fromTime, toTime: r.request.toTime, maxTripMinutes: r.request.maxTripMinutes,
    samples: Math.min(r.request.samples, 10), hailAndRideOff: r.request.hailAndRideOff || [],
  };
  if (cap != null && cap < NO_LIMIT) request.maxFare = cap;
  const token = ++state.routesToken;
  $("routes").hidden = false;
  $("routes-progress").hidden = false;
  $("routes-list").innerHTML = "";
  $("routes-context").textContent = `${cap == null ? "Any fare" : cap >= NO_LIMIT ? "No fare limit"
    : "Within " + money(cap)}, leaving between ${request.fromTime} and ${request.toTime}.`;
  map.getSource("route").setData({ type: "FeatureCollection", features: [] });
  try {
    const response = await fetch(API + "/routes", {
      method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify(request),
    });
    const body = await response.json();
    if (token !== state.routesToken) return;              // a newer request has been made
    if (!response.ok) throw new Error(body.error || response.statusText);
    state.routes = body;
    showRoutes();
  } catch (e) {
    if (token === state.routesToken) $("routes-list").innerHTML = `<p class="error">${escapeHtml(e.message)}</p>`;
  } finally {
    if (token === state.routesToken) $("routes-progress").hidden = true;
  }
}

function showRoutes () {
  const list = $("routes-list");
  const options = state.routes.options;
  list.innerHTML = "";
  if (!options.length) {
    list.innerHTML = `<p class="muted">No way to get there within ${state.routes.request.maxTripMinutes} min`
      + " on this budget. Try a higher budget or a longer trip.</p>";
    return;
  }
  options.forEach((o, i) => {
    const card = document.createElement("div");
    card.className = "option";
    const time = o.minSeconds === o.maxSeconds ? minutes(o.medianSeconds)
      : `${minutes(o.medianSeconds)} <span class="muted">(${minutes(o.minSeconds)} – ${minutes(o.maxSeconds)})</span>`;
    const fare = o.lowestFare === o.highestFare ? money(o.lowestFare)
      : `${money(o.lowestFare)} – ${money(o.highestFare)}`;
    const found = o.departuresFound == null ? ""
      : `<div class="muted">Best for its fare at ${o.departuresFound} of ${o.departuresSampled} departure times`
        + ` tried, for example leaving at ${o.typicalDeparture}.</div>`;
    card.innerHTML = `<div class="option-head"><span class="option-time">${time}</span>`
      + `<span class="option-fare">${o.lowestFare === 0 && o.highestFare === 0 ? "Free" : fare}</span></div>`
      + `<div class="chips">${o.legs.map(chip).join('<span class="sep">›</span>')}</div>`
      + `<ol class="legs" hidden>${o.legs.map(legText).join("")}</ol>${found}`;
    card.addEventListener("click", () => selectRoute(i));
    list.appendChild(card);
  });
  selectRoute(0);
}

function selectRoute (index) {
  const cards = [...$("routes-list").querySelectorAll(".option")];
  cards.forEach((c, i) => {
    c.classList.toggle("selected", i === index);
    c.querySelector(".legs").hidden = i !== index;
  });
  const option = state.routes.options[index];
  const features = [];
  const from = [state.origin.lon, state.origin.lat];
  const to = [state.destination.lon, state.destination.lat];
  for (const leg of option.legs) {
    const coordinates = leg.geometry || [from, to];
    features.push({ type: "Feature", properties: { type: leg.type },
      geometry: { type: "LineString", coordinates } });
    if (leg.type === "ride") {
      for (const p of [leg.board, leg.alight].filter((p) => p.lon != null)) {
        features.push({ type: "Feature", properties: { type: "stop", name: p.name },
          geometry: { type: "Point", coordinates: [p.lon, p.lat] } });
      }
    }
  }
  map.getSource("route").setData({ type: "FeatureCollection", features });
  emphasiseRoute(true);
  const b = bbox([[features.filter((f) => f.geometry.type === "LineString").flatMap((f) => f.geometry.coordinates)]]);
  if (b) map.fitBounds(b, { padding: { top: 120, bottom: 60, left: 60, right: 60 }, maxZoom: 15 });  // clear of the mode bar
}

// While a route is shown, fade the isochrones so the route stands out.
function emphasiseRoute (on) {
  map.setPaintProperty("budgets-fill", "fill-opacity", on ? 0.1 : 0.22);
  map.setPaintProperty("selected-fill", "fill-opacity", on ? 0.15 : 0.35);
  map.setPaintProperty("selected-line", "line-opacity", on ? 0.4 : 1);
}

function chip (leg) {
  if (leg.type === "walk") return `<span class="chip walk">Walk ${minutes(leg.seconds)}</span>`;
  return `<span class="chip ride" title="${escapeHtml(leg.routeLongName || leg.agency || "")}">`
    + `${escapeHtml(routeLabel(leg))}</span>`;
}

function legText (leg) {
  if (leg.type === "walk") {
    return `<li>Walk ${minutes(leg.seconds)}${leg.to ? " to " + escapeHtml(leg.to.name) : " to the destination"}.</li>`;
  }
  const wait = leg.waitSeconds ? ` Wait about ${minutes(leg.waitSeconds)}.` : "";
  const fare = leg.fareChange > 0
    ? (leg.fareEstimated ? `Pay about ${money(leg.fareChange)} (estimated fare).` : `Pay ${money(leg.fareChange)}.`)
    : leg.fareChange < 0
    ? `Fare adjusted by ${money(leg.fareChange)}.` : "No extra fare.";
  const agency = leg.agency ? ` (${escapeHtml(leg.agency)})` : "";
  return `<li>${wait} Take ${escapeHtml(routeLabel(leg))}${agency}`
    + ` at ${leg.boardTime} from ${escapeHtml(leg.board.name)};`
    + ` get off ${leg.alight.onStreet ? "on" : "at"} ${escapeHtml(leg.alight.name)}`
    + ` at ${leg.alightTime} (${minutes(leg.seconds)}). ${fare}</li>`;
}

// Route names such as "Minibus 146" already say what they are; bare numbers get the mode in front.
function routeLabel (leg) {
  const route = leg.route || "";
  return /^[\d\s\-\/A-Za-z]{0,4}$/.test(route) ? `${modeName(leg.mode)} ${route}`.trim() : route;
}

function modeName (mode) {
  return { bus: "Bus", metro: "Metro", rail: "Train", tram: "Tram", ferry: "Ferry" }[mode] || "Service";
}
function minutes (seconds) { return `${Math.max(1, Math.round(seconds / 60))} min`; }

// ---------------------------------------------------------------- help and networks

$("help-open").addEventListener("click", () => $("help").showModal());
if (!localStorage.getItem("tfc-help-seen")) {
  $("help").showModal();
  localStorage.setItem("tfc-help-seen", "1");
}

// The add dialog also edits an added network: kept files are listed, and new files are optional.
function openNetworkDialog (city) {
  const editing = !!city;
  $("add-form").reset();
  $("add-form").dataset.editing = editing ? city.id : "";
  $("add-title").textContent = editing ? "Edit this network" : "Add a network";
  $("add-intro").hidden = editing;
  $("edit-intro").hidden = !editing;
  $("keep-feeds").hidden = !editing;
  const form = $("add-form").elements;
  form.osm.required = !editing;
  form.gtfs.required = !editing;
  $("osm-label").textContent = editing
    ? `Street map: keep ${city.osm}, or upload a replacement (.osm.pbf)`
    : "Street map: OpenStreetMap extract (.osm.pbf) covering the whole area";
  $("gtfs-label").textContent = editing ? "GTFS feeds to add (.zip), if any"
    : "Public transport timetables: GTFS feeds (.zip), one or more";
  $("add-submit").textContent = editing ? "Save and rebuild" : "Upload and build";
  $("keep-feeds-list").innerHTML = "";
  if (editing) {
    form.name.value = city.name || "";
    form.continuousStopSpacingMeters.value = city.networkSettings?.continuousStopSpacingMeters ?? "";
    form.defaultDate.value = city.configuredDefaultDate || "";
    for (const file of city.gtfs || []) {
      const label = document.createElement("label");
      label.className = "check";
      label.innerHTML = `<input type="checkbox" name="keepGtfs" checked> ${escapeHtml(file)}`;
      label.querySelector("input").value = file;
      $("keep-feeds-list").appendChild(label);
    }
  }
  $("add-error").hidden = true;
  $("add-error").hidden = true;
  $("add-progress").hidden = true;
  $("add-submit").disabled = false;
  $("add").showModal();
}
$("add-open").addEventListener("click", () => openNetworkDialog(null));
$("edit-network").addEventListener("click", () => { if (state.city?.added) openNetworkDialog(state.city); });
$("add-cancel").addEventListener("click", () => $("add").close());

// Upload with XMLHttpRequest rather than fetch, to show the upload's progress: street maps can be large.
$("add-form").addEventListener("submit", (e) => {
  e.preventDefault();
  const form = new FormData($("add-form"));
  const editing = $("add-form").dataset.editing;
  if (editing && !form.getAll("keepGtfs").length && !form.getAll("gtfs").some((f) => f.size > 0)) {
    $("add-error").textContent = "Keep or add at least one GTFS feed.";
    $("add-error").hidden = false;
    return;
  }
  const xhr = new XMLHttpRequest();
  xhr.open(editing ? "PUT" : "POST", API + "/networks" + (editing ? "/" + encodeURIComponent(editing) : ""));
  $("add-error").hidden = true;
  $("add-progress").hidden = false;
  $("add-submit").disabled = true;
  const fill = $("add-progress").querySelector(".fill");
  xhr.upload.onprogress = (p) => {
    if (!p.lengthComputable) return;
    fill.style.width = `${Math.round(100 * p.loaded / p.total)}%`;
    $("add-progress-text").textContent = `Uploading: ${(p.loaded / 1e6).toFixed(1)} of ${(p.total / 1e6).toFixed(1)} MB`;
  };
  xhr.onload = () => {
    let body = {};
    try { body = JSON.parse(xhr.responseText); } catch (_) { /* not JSON */ }
    if (xhr.status === 201 || xhr.status === 202 || (editing && xhr.status === 200)) {
      $("add").close();
      loadCities(body.id);
    } else {
      $("add-error").textContent = body.error || `The upload failed (${xhr.status}).`;
      $("add-error").hidden = false;
      $("add-progress").hidden = true;
      $("add-submit").disabled = false;
    }
  };
  xhr.onerror = () => {
    $("add-error").textContent = "The upload failed: cannot reach the engine service.";
    $("add-error").hidden = false;
    $("add-submit").disabled = false;
  };
  xhr.send(form);
});

$("remove-network").addEventListener("click", async () => {
  const city = state.city;
  if (!city?.added) return;
  if (!confirm(`Remove the network "${city.name}" and delete its uploaded files from this computer?`)) return;
  const response = await fetch(API + "/networks/" + encodeURIComponent(city.id), { method: "DELETE" });
  const body = await response.json();
  if (!response.ok) { showError(body.error || response.statusText); return; }
  state.city = null;
  loadCities(state.cities.find((c) => c.id !== city.id)?.id);
});

// ---------------------------------------------------------------- helpers

// Budgets of one to four times the cheapest fare in the network's feeds; none (time-only) if it has no fares.
function suggestBudgets (city) {
  const lowest = Math.min(...(city.feeds || []).filter((f) => f.lowestPrice > 0).map((f) => f.lowestPrice));
  if (!city.feeds) return;                                  // not built yet: keep what is there
  $("budgets").value = Number.isFinite(lowest)
    ? [1, 2, 3, 4].map((k) => +(k * lowest).toFixed(2)).join(", ") : "";
}

// Stops the street map does not reach: the map probably does not cover the whole area.
function streetCoverage (city) {
  if (!city.unlinkedStops) return "";
  return `<p class="warning">${city.unlinkedStops.toLocaleString("en-GB")} of ${city.stops.toLocaleString("en-GB")}`
    + " stops are not near any street in the street map, so no trip can start or end there. The map may not"
    + " cover the whole area: try a larger extract.</p>";
}

// One-line summaries shown beside the headings of collapsed settings.
function updateSummaries () {
  const max = $("max-trip").value;
  $("trip-summary").textContent = `${$("date").value || "no date"}, ${$("from").value}–${$("to").value}, ≤ ${max} min`;
  const budgets = $("budgets").value.trim();
  $("fare-summary").textContent = budgets
    ? `${state.city?.currency || ""} ${budgets}${$("no-limit").checked ? ", no limit" : ""}`.trim() : "time only";
  const boxes = [...document.querySelectorAll("#hail-feeds input")];
  const off = boxes.filter((b) => !b.checked).map((b) => b.value);
  $("hail-summary").textContent = (off.length === boxes.length ? "off" : off.length ? `off for ${off.join(", ")}` : "on")
    + ($("hail-compare").checked ? ", compared" : "");
}
$("panel").addEventListener("input", updateSummaries);
$("panel").addEventListener("change", updateSummaries);

// A switch per feed whose GTFS allows hail-and-ride, kept as the user set it while the same feeds are shown.
function listHailAndRideFeeds (city) {
  const routes = city.hailAndRideRoutes || {};
  const feeds = Object.keys(routes);
  const key = city.id + ":" + feeds.join(",");
  $("hail").hidden = !feeds.length;
  if ($("hail-feeds").dataset.key === key) return;
  $("hail-feeds").dataset.key = key;
  $("hail-feeds").innerHTML = "";
  for (const feed of feeds) {
    const label = document.createElement("label");
    label.className = "check";
    const n = routes[feed];
    label.innerHTML = `<input type="checkbox" checked> ${escapeHtml(feed)} (${n} route${n === 1 ? "" : "s"})`;
    label.querySelector("input").value = feed;
    $("hail-feeds").appendChild(label);
  }
}

// Which feeds' routes have GTFS fares; rides on the others count as free, which users need to know.
function fareCoverage (city) {
  if (!city.feeds) return "";
  return city.feeds.map((f) => {
    const name = escapeHtml(f.feedId || "feed");
    if (f.routes === 0) return "";
    if (f.routesWithFares === f.routes) return `<p>Fares: all ${f.routes} routes of ${name} have fares.</p>`;
    const estimated = city.estimatedFareRoutes?.[f.feedId] || 0;
    if (estimated > 0) {
      const how = Object.entries(city.fareEstimates || {}).filter(([k]) => k.startsWith(f.feedId + " / "))
        .map(([k, v]) => `${k.slice(f.feedId.length + 3)}: ${v}`).join("\n");
      return `<p title="${escapeHtml(how)}">Fares: ${f.routesWithFares} of ${f.routes} routes of ${name} have fares; `
        + `the other ${estimated} use fares estimated from similar routes.</p>`;
    }
    const none = f.routesWithFares === 0;
    return `<p class="warning">${none ? `${name} has no fares` : `${f.routes - f.routesWithFares} of ${f.routes}`
      + ` routes of ${name} have no fare`}: their rides count as free.</p>`;
  }).join("");
}

function capLabel (cap) {
  if (cap == null) return "Any fare (time only)";
  if (cap >= NO_LIMIT) return "No fare limit";
  return money(cap);
}
function money (minorUnits) {
  const currency = state.city?.currency;
  const units = state.city?.fareUnitsPerCurrencyUnit || 100;
  const value = minorUnits / units;
  const number = Number.isInteger(value) ? value : value.toFixed(2);
  return currency ? `${currency} ${number}` : `${number}`;
}
function escapeHtml (s) { return s.replace(/[&<>"]/g, (c) => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;" }[c])); }
function showError (message) { $("error").textContent = message; $("error").hidden = false; }
function hideError () { $("error").hidden = true; }

const TILE = 256;
function pixelToLon (x, zoom) { return x / (TILE * 2 ** zoom) * 360 - 180; }
function pixelToLat (y, zoom) {
  const n = Math.PI - 2 * Math.PI * y / (TILE * 2 ** zoom);
  return 180 / Math.PI * Math.atan(Math.sinh(n));
}
function lonToPixel (lon, zoom) { return (lon + 180) / 360 * TILE * 2 ** zoom; }
function latToPixel (lat, zoom) {
  const r = lat * Math.PI / 180;
  return (1 - Math.log(Math.tan(r) + 1 / Math.cos(r)) / Math.PI) / 2 * TILE * 2 ** zoom;
}
