/** Pages opened at the same time. Only for reading: whatever changes the app goes one after another. */
const AT_ONCE = 6;

/** `use` for every item, a few at a time; the results keep the order of the items. */
export async function atOnce<T, R>(items: T[], use: (item: T) => Promise<R>): Promise<R[]> {
  const out = new Array<R>(items.length);
  let next = 0;
  const work = async () => {
    for (let i = next++; i < items.length; i = next++) out[i] = await use(items[i]);
  };
  await Promise.all(Array.from({ length: Math.min(AT_ONCE, items.length) }, work));
  return out;
}
