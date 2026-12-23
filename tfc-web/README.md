# Fare-aware accessibility tool: running it

This folder is the web interface of Transport for Cairo's (TfC) fare-aware accessibility tool. The engine service
(`com.conveyal.r5.tfc.service.EngineService`, in this repository) serves it and answers its requests. Everything runs
on one computer; nothing is sent elsewhere apart from the background map tiles.

## What you need

- **Java Development Kit (JDK) 25**, for example Eclipse Temurin. Set `JAVA_HOME` to it.
- **Gradle 9** on the `PATH`. The repository has no Gradle wrapper.
- **This repository**, on the `tfc/integration` branch.
- **Memory:** the service starts with an 8 GB heap, so 16 GB of RAM is advisable. A town needs far less; Greater
  Cairo needs about 6 GB.
- **Inputs for each network** (optional at start: networks can also be added from the page):
  - a street map: an OpenStreetMap extract (`.osm.pbf`), for example from https://download.geofabrik.de/ or
    https://extract.bbbike.org/;
  - one or more GTFS feeds (`.zip`). Fares come only from the feeds' `fare_attributes.txt` and `fare_rules.txt`;
    routes without a fare are given one estimated from the feed's priced routes (by agency and route length).

## Quick start with the Greater Cairo example

1. Download `example-cairo.zip` from the [releases page](https://github.com/transportforcairo/r5/releases) and unzip
   it into the repository folder, so that `example-cairo` sits next to `tfc-web`.
2. From the repository folder, run:

   ```
   gradle runTfcService -Pconfig=example-cairo/cairo.json
   ```

3. When the log says `The cairo network is ready`, open http://localhost:7070/.

To use your own city, follow the steps below.

## 1. Write a settings file

Create a JSON file anywhere, for example `tfc-tool/service.json`. Paths in it are relative to the file itself.

```json
{
  "port": 7070,
  "cacheDirectory": "cache",
  "webDirectory": "/path/to/r5/tfc-web",
  "allowAddingNetworks": true,
  "cities": [
    {
      "id": "cairo",
      "name": "Greater Cairo",
      "osm": "data/GCR.osm.pbf",
      "gtfs": ["data/metro.zip", "data/bus.zip"],
      "network": { "continuousStopSpacingMeters": 100 },
      "defaultDate": "2027-01-13"
    }
  ]
}
```

- `webDirectory` is this folder (`tfc-web` in the repository); use its full path, or a path relative to the file.
- `host` is `127.0.0.1` if left out, so only this computer can open the page. Set `"0.0.0.0"` to share it on a
  network you trust. The service has no sign-in: anyone who can reach it can add, edit and remove networks, unless
  `allowAddingNetworks` is `false`. Do not put it on the open internet as it is.
- `cities` may be empty (`[]`): then every network is added from the page.
- `network.continuousStopSpacingMeters` sets how far apart (in metres) riders can board and alight along routes whose
  GTFS allows continuous pick-up or drop-off (hail-and-ride); 50 m if left out. Routes without those fields stop only
  at their stops. Hail-and-ride can be switched off per feed for each calculation (`hailAndRideOff`), and compared
  with no hail-and-ride (`compareWithoutHailAndRide`), without building the network again.
- `defaultDate` is optional. Without it, the date with the most services in the feeds is used.
- `cacheDirectory` keeps built networks and networks added from the page. Delete a network's `.dat` file there to
  force a rebuild.

## 2. Start the service

In a terminal, from the repository folder (Windows, macOS or Linux):

```
gradle runTfcService -Pconfig=/path/to/tfc-tool/service.json
```

The first start builds each network from its files: under a minute for a town, a few minutes for Greater Cairo.
Later starts load the saved network in a few seconds. The service is ready when the log says
`The <id> network is ready`.

## 3. Open the page

Go to http://localhost:7070/ in a browser. "How to use" on the page explains the steps.

To stop the service, press Ctrl+C in its window.

## Programming interface

The same service answers JSON requests, for use from scripts:

| Request | What it does |
|---|---|
| `GET /health` | Service status and the state of each network |
| `GET /cities` | Networks, their feeds, fare coverage and default dates |
| `POST /isochrone` | Travel times from one point to every grid cell, for each fare budget |
| `POST /routes` | The route options between two points, with legs, times and fares |
| `POST /networks` | Add a network from uploaded files (multipart form) |
| `PUT /networks/{id}` | Edit a network added that way |
| `DELETE /networks/{id}` | Remove a network added that way, with its files |

The request fields are documented in `IsochroneRequest.java` and `RoutesRequest.java` in
`src/main/java/com/conveyal/r5/tfc/service/`.
