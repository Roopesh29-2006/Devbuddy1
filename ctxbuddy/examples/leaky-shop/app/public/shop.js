async function show() {
  const products = await (await fetch('/api/products')).json();
  document.querySelector('#products').replaceChildren(
    ...products.map((p) => Object.assign(document.createElement('li'), { textContent: p.name }))
  );
}
document.querySelector('#reload').addEventListener('click', show);
show();
