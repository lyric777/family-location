import { useMemo, useState } from 'react';
import { StyleSheet, Text, View } from 'react-native';
import {
  Camera,
  GeoJSONSource,
  Layer,
  Map as MapLibreMap,
  TransformRequestManager,
} from '@maplibre/maplibre-react-native';

type FamilyMapLocation = {
  deviceId: string;
  latitude: number;
  longitude: number;
};

const MAP_STYLE_URL = 'https://tiles.openfreemap.org/styles/liberty';

TransformRequestManager.addHeader({
  id: 'family-location-openfreemap-user-agent',
  match: 'tiles\\.openfreemap\\.org',
  name: 'User-Agent',
  value: 'FamilyLocation/0.1 (+https://github.com/lyric777/family-location)',
});

export function FamilyLocationMap({ locations }: { locations: FamilyMapLocation[] }) {
  const [mapFailed, setMapFailed] = useState(false);
  const [cameraState] = useState(() => {
    const longitudes = locations.map((location) => location.longitude);
    const latitudes = locations.map((location) => location.latitude);
    const west = Math.min(...longitudes);
    const east = Math.max(...longitudes);
    const south = Math.min(...latitudes);
    const north = Math.max(...latitudes);

    if (locations.length === 1 || (west === east && south === north)) {
      return {
        center: [longitudes[0], latitudes[0]] as [number, number],
        zoom: 14,
      };
    }

    return {
      bounds: [west, south, east, north] as [number, number, number, number],
      padding: { top: 56, right: 48, bottom: 56, left: 48 },
    };
  });

  const points = useMemo(() => ({
    type: 'FeatureCollection' as const,
    features: locations.map((location) => ({
      type: 'Feature' as const,
      geometry: {
        type: 'Point' as const,
        coordinates: [location.longitude, location.latitude],
      },
      properties: { label: location.deviceId.slice(0, 12) },
    })),
  }), [locations]);

  return (
    <View style={styles.container}>
      <MapLibreMap
        androidView="texture"
        style={styles.map}
        mapStyle={MAP_STYLE_URL}
        onDidFailLoadingMap={() => setMapFailed(true)}
        onDidFinishLoadingMap={() => setMapFailed(false)}>
        <Camera initialViewState={cameraState} />
        <GeoJSONSource id="family-locations" data={points}>
          <Layer
            id="family-location-dots"
            type="circle"
            paint={{
              'circle-radius': 8,
              'circle-color': '#2563eb',
              'circle-stroke-color': '#ffffff',
              'circle-stroke-width': 2,
            }}
          />
          <Layer
            id="family-location-labels"
            type="symbol"
            layout={{
              'text-field': ['get', 'label'],
              'text-size': 12,
              'text-offset': [0, 1.4],
              'text-allow-overlap': true,
            }}
            paint={{
              'text-color': '#111827',
              'text-halo-color': '#ffffff',
              'text-halo-width': 1.5,
            }}
          />
        </GeoJSONSource>
      </MapLibreMap>
      {mapFailed ? (
        <Text style={styles.error}>Map tiles could not be loaded. Check this device's internet connection.</Text>
      ) : null}
      <Text style={styles.attribution}>© OpenStreetMap contributors · OpenFreeMap</Text>
    </View>
  );
}

const styles = StyleSheet.create({
  container: {
    height: 320,
    overflow: 'hidden',
    borderRadius: 12,
    backgroundColor: '#e5e7eb',
  },
  map: { flex: 1 },
  error: {
    position: 'absolute',
    top: 8,
    left: 8,
    right: 8,
    padding: 8,
    borderRadius: 6,
    backgroundColor: '#ffffffee',
    color: '#7f1d1d',
    fontSize: 12,
  },
  attribution: {
    position: 'absolute',
    right: 6,
    bottom: 4,
    paddingHorizontal: 5,
    paddingVertical: 2,
    borderRadius: 4,
    backgroundColor: '#ffffffdd',
    color: '#111827',
    fontSize: 10,
  },
});
