# Notice

This repository is Transport for Cairo's (TfC) fork of [Conveyal R5](https://github.com/conveyal/r5). It adds a
fare-aware accessibility tool: an engine service and web page that show where you can get to, in how long and for
how much, including hail-and-ride (continuous pick-up and drop-off) services.

## Licence

The code, including TfC's changes, is released under the MIT licence in [LICENSE](LICENSE). R5 itself is
copyright Conveyal LLC; TfC's changes are copyright Transport for Cairo.

## Name and logo

The name "Transport for Cairo", "مواصلة للقاهرة" and the TfC logo (`tfc-web/img/tfc-logo.png`) are trademarks of
Transport for Cairo. They are not covered by the MIT licence. You may keep them unchanged when you run or share
this tool as published here. If you change the tool and publish or host your version, remove the TfC name and logo
from it, or make clear that it is not TfC's, and do not suggest that TfC made or endorses it.

## Data

No data is licensed under this repository's licence:

- **Street maps** come from OpenStreetMap, © OpenStreetMap contributors, under the Open Database Licence (ODbL).
  Anyone who shares a network built from it must credit OpenStreetMap and follow the ODbL.
- **Public transport timetables (GTFS feeds)** keep the licence of whoever published them. The Greater Cairo feeds in
  the example download are © Transport for Cairo, under
  [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/).
- **The background map** on the page is CARTO's Positron style, © CARTO, under CARTO's terms of use.

## Credits

Routing: [R5](https://github.com/conveyal/r5) by Conveyal. Map display: [MapLibre GL JS](https://maplibre.org/).
Isochrone outlines: [d3-contour](https://github.com/d3/d3-contour).
