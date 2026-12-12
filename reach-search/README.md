# Reach search

Find places by **real travel time or road distance** instead of straight-line distance.
For example, every pool within a 60-minute drive, or every restaurant within a 1 km walk.

## Use it
Open `index.html` in any browser. It's one file, with no install and no API keys.
For "My location" to work, serve it over HTTPS (e.g. GitHub Pages); otherwise search an address or tap the map.

1. Set a starting point (address, your location, or tap the map).
2. Pick a category, or type a name (`Starbucks`) or an OpenStreetMap tag (`amenity=bar`).
3. Choose Car / Walk / Bike and a limit in minutes or km by road.
4. You get a count, the reachable area on the map, and a list sorted by travel time.
   Each result has Google Maps and Apple Maps links to start navigation.

## How it works
- **Reachable area**: Valhalla isochrone API (free public server run by FOSSGIS).
- **Places**: OpenStreetMap via the Overpass API, limited to that area.
- **Exact times**: Valhalla matrix for the nearest 200 results.

## Limits
- Free public servers: max 120 min, and roughly 100 km by car, 15 km walking, 50 km by bike. Big searches can be slow or rate-limited.
- Place coverage depends on OpenStreetMap in your area. It's usually good in cities and patchier elsewhere.
  A paid places provider (Google Places, Foursquare) could be swapped in later for better coverage.
- Drive times don't include live traffic.
