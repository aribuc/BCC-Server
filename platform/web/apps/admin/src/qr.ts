import qrcode from "qrcode-generator";

export function qrSvg(text: string): string {
  const q = qrcode(0, "M");
  q.addData(text);
  q.make();
  return q.createSvgTag({ scalable: true, margin: 2 });
}

/** Address and code in one: the apps scan it at the sign-in (docs/server-code.md). */
export const serverQr = (address: string, code: string) => qrSvg(`bccserver:${address}/${code}`);
