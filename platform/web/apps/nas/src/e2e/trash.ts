/**
 * Restore / delete for good in parts of 1000. The server takes a request as a whole or not at all: if another device removed or
 * restored one of the items in the meantime (404/409), get the news and go on with those still in the trash (like the apps).
 */
export async function trashSteps(ids: string[], send: (ids: string[]) => Promise<unknown>, sync: () => Promise<unknown>,
                                 inTrash: (id: string) => boolean) {
  for (let i = 0; i < ids.length; i += 1000) {
    const part = ids.slice(i, i + 1000);
    try { await send(part); }
    catch (e) {
      const status = (e as { status?: number }).status;
      if (status !== 404 && status !== 409) throw e;
      await sync();
      const left = part.filter(inTrash);
      if (left.length === part.length) throw e;          // nothing changed: a real refusal
      if (left.length) await send(left);
    }
  }
  await sync();
}
