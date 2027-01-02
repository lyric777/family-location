const base = require('./app.json');

module.exports = ({ config }) => {
  const relayUrl = process.env.EXPO_PUBLIC_RELAY_URL?.trim();
  const plugins = config.plugins ?? base.expo.plugins ?? [];
  return {
    ...base.expo,
    ...config,
    plugins: [...new Set([...plugins, '@maplibre/maplibre-react-native'])],
    extra: {
      ...base.expo.extra,
      ...config.extra,
      ...(relayUrl ? { relayUrl: relayUrl.replace(/\/$/, '') } : {}),
    },
  };
};
