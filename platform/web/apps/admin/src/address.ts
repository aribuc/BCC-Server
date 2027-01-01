// deploy/install.sh puts this server's address in here; in the BCC app for everybody it is empty (deploy/for-everyone.sh)
const FIRST = "192.168.178.89";

/** IP address of the server. The app always opens the page with it, a browser may also use a name like admin.bcc.home.arpa. */
export const IP = /^[\d.]+$/.test(location.hostname) ? location.hostname : FIRST || location.hostname;
