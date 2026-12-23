# Fare-aware accessibility tool: technical overview

Transport for Cairo (TfC), version 0.1, December 2026

This document explains what Transport for Cairo's fork of Conveyal R5 adds, how it works and how it was checked.
To install and run the tool, see [tfc-web/README.md](../../tfc-web/README.md).

## 1. Why this tool

Accessibility tools usually measure how far people can travel within a time limit. In many cities, including those
where TfC works, that picture is incomplete in two ways:

- **Much public transport is hail-and-ride.** Microbuses, minibuses and similar services pick people up and drop them
  off almost anywhere along a route, not only at stops. Routing engines that only know stops understate how far these
  services take people.
- **Fares are a real barrier.** The fastest route is of little use to someone who cannot pay for it, and fares across
  modes are rarely integrated. Studies in Rio de Janeiro show that adding fare limits changes accessibility
  inequality in ways that time alone does not reveal (Herszenhut et al., 2022).

The tool answers both. A user chooses a network, drops a pin, sets a time limit and fare budgets, and sees the areas
reachable within each budget. Clicking any place lists the ways to get there, with each leg, its timing and its fare.

## 2. Choice of routing engine

TfC compared four options and chose R5.

| Criterion | R5 | OpenTripPlanner 2 | MOTIS 2 | Own engine |
|---|---|---|---|---|
| Built for accessibility | Yes | No (trip planner) | Partly | As built |
| Flexible services | On-demand zones; no hail-and-ride | Experimental | Announced | Full control |
| Fares inside the search | Yes (time and fare) | No (priced afterwards) | Unclear | Full control |
| Language and licence | Java, MIT | Java, LGPL | C++, MIT | Ours |

R5 is the only open engine that keeps the trade-off between time and fare inside the search, which is the harder of
the two problems. It is designed for accessibility analysis and widely used through the r5r and r5py packages
(Pereira et al., 2021). Changes to the engine are kept small and separate, so that they can be offered to Conveyal.

### How R5 finds routes, in brief

R5 searches public transport with RAPTOR (Delling et al., 2015). It works in rounds: the first round finds every stop
reachable with one ride, the second with two rides, and so on. Walking connects the origin to stops, stops to each
other and stops to every destination.

Fares make this harder, because the price of a ride can depend on earlier rides. A slower but cheaper route to one
stop may lead to a better journey later. R5 therefore uses McRAPTOR for fares: at each stop it keeps every journey
that no other journey beats on both time and fare (Conway and Stewart, 2019). Journeys over the fare budget are
dropped as soon as they exceed it.

Waiting time matters, and with frequency-based services the exact timetable is unknown. R5 tries many departure times
within a window and, for frequency-based services, many random timetables, and reports the median travel time
(Conway et al., 2017, 2018).

## 3. What the fork adds

| Part | What it does | Where |
|---|---|---|
| Engine (R5, extended) | Reads hail-and-ride fields, adds hop points, finds journeys by time and fare | `src/main/java/com/conveyal/r5/` |
| Fare calculator | Prices journeys from the feeds' GTFS fare rules during the search | `GtfsFareRulesCalculator` |
| Engine service | Builds and caches networks; answers isochrone, route and network requests over HTTP | `com.conveyal.r5.tfc.service` |
| Web interface | Map page for choosing a network, a point and budgets, and for reading results | `tfc-web/` |

### 3.1 Hail-and-ride routes

GTFS describes hail-and-ride service with two fields, `continuous_pickup` and `continuous_drop_off`, on a route or on
each stop time. R5 ignored them. The fork reads them into each route pattern, hop by hop. Routes without these
fields, or with them blank, stop only at their stops, as before.

**Hop points.** Along every hop where the feed allows hail-and-ride, the engine places hop points along the route's
shape, 50 m apart by default (configurable per network). Each hop point knows how far along the hop it lies, so its
departure time is interpolated between the two stops. Both of R5's routers, time-only and fare-aware, let riders
board and alight at hop points. The fare router also records where along the hop a rider boarded and alighted, for
fares that depend on distance.

**Sharing hop points.** Many informal routes run along the same streets. Giving each route its own hop points made
Greater Cairo's network too large for 8 GB of memory (153,029 stops at 100 m spacing). Hop points are now shared: a
new point close to an existing stop or hop point of the same feed and fare zone reuses it. Greater Cairo then has
21,475 stops and hop points (22,874 with the feeds of December 2026). The cost is a short, bounded extra walk.

**Switching it off.** Hail-and-ride can be switched off per feed for any calculation, without rebuilding the
network: the routers simply skip the hop points of that feed's routes. The page can also compare results with and
without hail-and-ride, showing the area that hail-and-ride adds.

### 3.2 Fares from GTFS

R5 can apply fares inside the search, but only through a fare calculator written in Java for each city. The fork adds
a general calculator that reads the standard GTFS fare files, `fare_attributes.txt` and `fare_rules.txt`, so any
city's fares can be used without code.

The calculator groups consecutive rides into fares and keeps the cheapest grouping. A fare covers a group of rides
when:

- the routes are listed in its rules, or it lists none
- the first boarding zone and the last alighting zone match a rule (zone and station-to-station fares)
- any zones the trip passes through match the rule, if the rule names them
- the group stays within the fare's number of transfers and time limit

Each feed's fares apply only to that feed's routes, so a trip that uses two feeds pays the fare of each.

**Routes without a fare.** Feeds often price only some routes. Counting the others as free would make budgets
meaningless wherever those routes matter, so the tool estimates a flat fare for each route that no fare covers,
from the routes of the same feed that have a fare of their own:

1. if the route's agency has at least 10 priced routes and their fares rise with route length, a straight line of
   fare against route length, kept within that agency's lowest and highest fares
2. otherwise the median fare of the agency's priced routes
3. otherwise, for an agency with no priced routes, the median fare of the feed's priced routes

Estimates are rounded like the feed's own fares. A feed with no fares at all gets no estimates, and its rides stay
free. The page says how many routes use estimated fares, and route options mark those fares as estimates. In the
Greater Cairo bus feed of December 2026, 533 of 984 routes have fares; microbus fares follow route length as
about EGP 7.60 plus EGP 0.43 per km.

**One search for all budgets.** A journey that fits a lower budget is never discarded in favour of a dearer one, so a
single search with the highest budget holds the best journey for every lower budget. The tool answers all budgets
from one search.

### 3.3 Fixes to R5

Running R5's fare router on Greater Cairo exposed defects that also affect other users of R5. Each was fixed with a
test that failed before the fix.

| Defect | Effect before the fix |
|---|---|
| Fare router kept pruning data between departure times (conveyal/r5 issue #499) | Later departures found no route when a destination was given |
| Fare router built its own access search | On-demand access services were ignored when fares were on |
| On-demand egress rejected with fares | Requests combining fares and on-demand egress failed |
| Frequency-based trips boarded wrongly | The fare router boarded the last period of the day instead of the next vehicle |
| Patterns mixing scheduled and frequency-based trips | The fare router refused them |
| Fares of several feeds | Each feed's fares replaced the previous feed's |

### 3.4 Speed

A tool used by clicking on a map must answer in seconds. The first fare-aware runs on Greater Cairo took four to six
minutes per budget. The changes below, each checked to give identical travel times at all 25,521 test destinations,
brought one point with four budgets down to about six seconds on a laptop (Intel i7-10510U, 8 threads).

The feeds of December 2026 have different fares on hundreds of bus routes, which gives the search many more
combinations of time and fare to keep. The last change in the table answers that: at four Cairo locations it cut a new
calculation from 6–25 s to 3–5 s, with identical travel times. Some departure windows still take about 10 s.

| Change | Why it helps |
|---|---|
| Answer all budgets from one search | One search instead of one per budget |
| Run departure-time samples in parallel | Uses every processor core |
| Share hop points between routes | About seven times fewer stops to search |
| Skip journeys beaten whatever their fare | Avoids pricing journeys that cannot matter |
| Keep search data in arrays | Faster than hash-table lookups |
| Match fares by number codes and price only the new ride | Fare matching was half the search time |
| Keep only the cheapest riders on each vehicle when its fare is flat | On a flat fare, a rider who has paid more so far can never do better on the same vehicle |
| Route options on several threads | Route options between two places dropped from 37 s to 2–6 s |

### 3.5 Engine service

The engine service is a small Java web server around R5. It builds each network from its street map and GTFS feeds
and saves it, so later starts take seconds. A saved network is identified by a key made from its input files, its
settings and R5's network format, so any change to the inputs builds a fresh network. Each result records the R5
version, the network key, how fares were applied and whether hail-and-ride was on, so results can be traced and
reproduced.

One calculation runs at a time, because each already uses every processor core. Recent answers are kept in memory.
Networks can be added, edited and removed from the page; an edited network replaces the current one only once it is
ready. The requests are listed in the run guide.

The service has no sign-in. By default it answers only the computer it runs on.

### 3.6 Web interface

The page uses MapLibre with the CARTO Positron basemap. The user:

1. chooses a network, or adds one by uploading a street map and GTFS feeds
2. sets the date, the departure window, the longest trip and the fare budgets
3. clicks the map to set the starting point
4. moves sliders to change the travel time and budget shown; hovering reads the travel time
5. clicks any place to list the ways to get there within the budget, then clicks a route to draw it
6. saves the result as GeoJSON for GIS software

For a destination, the tool lists the fastest option and each cheaper option still worth taking, plus walking all
the way when practical. Each option gives the typical travel time, its range across departure times, the fare and
step-by-step legs. Boarding and alighting between stops are named after the street between the two nearest stops.

## 4. Validation

**Tests.** Every change to the engine has an automated test on a small made-up feed where the right answer is known.
For hail-and-ride, native routing is compared with the same feed rewritten with dense virtual stops: travel times
match within one minute, and are never longer than without hail-and-ride. With hail-and-ride switched off, travel
times equal those of the same feed without the hail-and-ride fields exactly, in both routers. The engine service has
its own tests that start a real service, build a network, and request isochrones and routes.

**Departure-time samples.** Each sample costs time, so TfC compared runs with few samples against reference runs with
many, at four Cairo locations, three times each (budget EGP 10; times measured before the last speed-up, which
roughly halved them).

| Samples | Time per point | Mean error in median travel time | Destinations off by more than 2 minutes |
|---|---|---|---|
| 5 | 7 s | 1.1 min | 11% |
| 10 | 14 s | 0.9 min | 7% |
| 20 | 28 s | 0.6 min | 2% |
| 40 | 57 s | 0.5 min | 1% |

The interface shows a first view from 5 samples and lets the user recalculate with more. Reports and comparisons
between scenarios should use 20.

**Metro fares.** A run from Maadi on the Cairo metro alone counted the stations reachable within 90 minutes under
each budget. Of 79 stations, 70 were first reached at exactly the budget the fare table gives; the other nine were
reached under a lower budget by riding to a cheaper station and walking the rest, which is correct.

**Hail-and-ride in Cairo.** From central Cairo, the area reached within 30 to 60 minutes is about 28% to 38% larger
with bus hail-and-ride than without it (measured on the feeds before December 2026). From places far from stops the difference can be several times larger.

## 5. Known limitations

- **GTFS Fares v1 only.** Feeds that use only the newer GTFS Fares v2 files show as having no fares.
- **No transfer discounts between feeds.** Each feed's fares apply to its own routes. If two feeds use the same fare
  identifier, the last one loaded wins.
- **Distance fares need zones.** Distance-based fares can be written as zones; a calculator for distance bands is not
  built yet.
- **Sampling noise.** Results come from samples of departure times and random timetables, so two identical requests
  can differ slightly (see section 4).
- **Not yet built:** citywide accessibility surfaces with opportunity data (jobs, schools, clinics), and fares on
  on-demand legs.
- **No sign-in.** Anyone who can reach the service can add, edit or remove networks. Run it on your own computer or a
  trusted network only.
- **Upstream changes.** Conveyal may remove R5's point-to-point code, which the route options rely on.

## References

Conway, M. W., Byrd, A., & van der Linden, M. (2017). Evidence-based transit and land use sketch planning using
interactive accessibility methods on combined schedule and headway-based networks. *Transportation Research Record,
2653*(1), 45–53. https://doi.org/10.3141/2653-06

Conway, M. W., Byrd, A., & van Eggermond, M. (2018). Accounting for uncertainty and variation in accessibility metrics
for public transport sketch planning. *Journal of Transport and Land Use, 11*(1), 541–558.
https://doi.org/10.5198/jtlu.2018.1074

Conway, M. W., & Stewart, A. F. (2019). Getting Charlie off the MTA: A multiobjective optimization method to account
for cost constraints in public transit accessibility metrics. *International Journal of Geographical Information
Science, 33*(9), 1759–1787. https://doi.org/10.1080/13658816.2019.1605075

Delling, D., Pajor, T., & Werneck, R. F. (2015). Round-based public transit routing. *Transportation Science, 49*(3),
591–604.

Herszenhut, D., Pereira, R. H. M., Portugal, L. da S., & Oliveira, M. H. de S. (2022). The impact of transit monetary
costs on transport inequality. *Journal of Transport Geography, 99*, 103309.
https://doi.org/10.1016/j.jtrangeo.2022.103309

Pereira, R. H. M., Saraiva, M., Herszenhut, D., Braga, C. K. V., & Conway, M. W. (2021). r5r: Rapid realistic
routing on multimodal transport networks with R5 in R. *Findings*. https://doi.org/10.32866/001c.21262
