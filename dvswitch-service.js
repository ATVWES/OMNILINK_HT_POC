/**
 * Standalone entry point for the DVSwitch WebSocket bridge.
 *
 * On Windows the bridge is started inside the Electron main process. The
 * Raspberry Pi appliance has no Electron, so this launcher runs the same
 * backend module as a plain systemd service.
 *
 * The bridge listens on loopback only (see dvswitch-bridge.js). The portal
 * terminates TLS and proxies /omnilink/ws/dvswitch to it, so browsers reach it
 * over wss:// on the same origin as the app.
 */

const { startDvSwitchBridge } = require('./backend/dvswitch-bridge');

startDvSwitchBridge()
  .then((wss) => {
    if (!wss) {
      console.error('[dvswitch] bridge did not start (port already in use)');
      process.exit(1);
    }
  })
  .catch((error) => {
    console.error('[dvswitch] failed to start bridge:', error && error.message ? error.message : error);
    process.exit(1);
  });

for (const signal of ['SIGINT', 'SIGTERM']) {
  process.on(signal, () => process.exit(0));
}
