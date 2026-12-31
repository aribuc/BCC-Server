/** Opened by IP (inside the BCC Android app): the other sites live on ports instead of names. */
const ipMode = /^\d{1,3}(\.\d{1,3}){3}$/.test(location.hostname);
export const NAS_URL = ipMode ? `https://${location.hostname}:8443` : "https://nas.bcc.home.arpa";
export const ADMIN_URL = ipMode ? `https://${location.hostname}:8444` : "https://admin.bcc.home.arpa";
