export const $ = id => document.getElementById(id);
const icons = {
  film: 'M3 3h18v18H3z M7 3v18M17 3v18M3 8h4M17 8h4M3 16h4M17 16h4M7 12h10',
  users: 'M15 21v-2a5 5 0 0 0-5-5H7a5 5 0 0 0-5 5v2 M12.5 7a4 4 0 1 1-8 0 4 4 0 1 1 8 0M16 3.4a4 4 0 0 1 0 7.3M18 14a5 5 0 0 1 4 5v2',
  userPlus: 'M15 21v-2a5 5 0 0 0-5-5H7a5 5 0 0 0-5 5v2 M12.5 7a4 4 0 1 1-8 0 4 4 0 1 1 8 0M16 9h7M19.5 5.5v7',
  slots: 'M6 3h12M6 21h12M8 3v4c0 1 2 3 4 5s4 4 4 5v4M16 3v4c0 1-2 3-4 5s-4 4-4 5v4',
  chat: 'M6 3h12a3 3 0 0 1 3 3v9a3 3 0 0 1-3 3h-8l-6 4v-5a3 3 0 0 1-1-2V6a3 3 0 0 1 3-3z M7 8h10 M7 13h6',
  terminal: 'M3 4h18v16H3zM7 9l3 3-3 3M13 15h4',
  radio: 'M14 12a2 2 0 1 1-4 0 2 2 0 1 1 4 0 M8 7a6.5 6.5 0 0 0 0 10M16 7a6.5 6.5 0 0 1 0 10 M5 4a10.6 10.6 0 0 0 0 16M19 4a10.6 10.6 0 0 1 0 16',
  shield: 'M12 2l8 3v6q0 7-8 11Q4 18 4 11V5zM8.5 11.8l2.4 2.5 4.8-5.1',
  chart: 'M3 3v18h18M8 16v-5M13 16V5M18 16V8',
  sheet: 'M14 2H5v20h14V7zM14 2v5h5M8 11h8v7H8zM8 14.5h8M12 11v7',
  menu: 'M3 6h18M3 12h18M3 18h18',
  download: 'M12 3v12m-5-5 5 5 5-5M4 15v5h16v-5',
  upload: 'M12 15V3M7 8l5-5 5 5M4 15v5h16v-5',
  box: 'M12 2l9 5v10l-9 5-9-5V7z M3 7l9 5 9-5M12 12v10 M7.5 4.5l9 5',
  play: 'M6 3l15 9-15 9z',
  unlock: 'M4 11h16v10H4zM8 11V7a4 4 0 0 1 8-1M12 15v2',
  check: 'M4 12l5 5L20 6',
  folder: 'M3 5h7l2 3h9v12H3zM3 11h18',
  refresh: 'M21 3v6h-6M3 21v-6h6M21 9a9.5 9.5 0 0 0-17-2M3 15a9.5 9.5 0 0 0 17 2',
  eye: 'M2 12Q12-3 22 12 12 27 2 12zM15 12a3 3 0 1 1-6 0 3 3 0 1 1 6 0',
  plus: 'M12 4v16M4 12h16',
  list: 'M9 6h12M9 12h12M9 18h12M3 6h1M3 12h1M3 18h1',
  send: 'M2 10 22 2l-8 20-3-9z M11 13 22 2',
  layers: 'M2 7l10-5 10 5-10 5zM2 12l10 5 10-5M2 17l10 5 10-5',
  sun: 'M12 4V2m0 20v-2m8-8h2M2 12h2m13.66-5.66 1.41-1.41M4.93 19.07l1.41-1.41m0-11.32L4.93 4.93m14.14 14.14-1.41-1.41M16 12a4 4 0 1 1-8 0 4 4 0 0 1 8 0',
  moon: 'M21 12.79A9 9 0 1 1 11.21 3 7 7 0 0 0 21 12.79z'
};

export function icon(node, name = node.dataset.icon) {
  const ns = 'http://www.w3.org/2000/svg';
  const svg = document.createElementNS(ns, 'svg');
  svg.setAttribute('viewBox','0 0 24 24');
  svg.setAttribute('aria-hidden','true');
  const path = document.createElementNS(ns,'path');
  path.setAttribute('d', icons[name]);
  svg.append(path);
  node.prepend(svg);
}

export function el(tag, text = '', css = '') {
  const node = document.createElement(tag);
  node.textContent = text;
  if (css) node.className = css;
  return node;
}

export function notice(id, message = '', type = '') {
  const node = $(id);
  node.textContent = message;
  node.className = ('notice ' + type).trim();
  node.hidden = !message;
}

export const num = (value, decimals = 0) => Number(value).toLocaleString('vi-VN', {maximumFractionDigits:decimals});
export const size = n => n >= 1048576 ? num(n/1048576,2) + ' MiB' : n >= 1024 ? num(n/1024,2) + ' KiB' : n + ' byte';
export const ms = n => num(n,3) + ' ms';

export async function request(path, options = {}) {
  let response;
  try {
    response = await fetch('resources/' + path, options);
  } catch {
    throw new Error('Mất kết nối máy chủ. Hãy kiểm tra Docker và thử lại.');
  }
  const data = await response.json().catch(() => null);
  if (!response.ok || !data) throw new Error(data?.error || 'Máy chủ chưa trả được dữ liệu. Hãy tải lại trang.');
  return data;
}

export function post(path, body = {}) {
  return request(path, {method:'POST', headers:{'Content-Type':'application/json'}, body:JSON.stringify(body)});
}

export async function run(button, feedback, message, action) {
  if (button.disabled) return;
  button.disabled = true;
  button.setAttribute('aria-busy','true');
  notice(feedback, message);
  try {
    await action();
  } catch (error) {
    notice(feedback, error.message, 'bad');
  } finally {
    button.disabled = false;
    button.removeAttribute('aria-busy');
  }
}

export function submit(id, pending, action, feedback = id + '-note') {
  const form = $(id);
  form.addEventListener('submit', event => {
    event.preventDefault();
    const fields = Object.fromEntries(new FormData(form));
    run(form.querySelector('button[type=submit]'), feedback, pending, () => action(fields, form));
  });
}

export function table(id, rows, empty) {
  const tbody = $(id);
  tbody.replaceChildren();
  for (const row of rows) {
    const tr = el('tr');
    for (const value of row) {
      const td = el('td');
      td.append(value instanceof Node ? value : String(value));
      tr.append(td);
    }
    tbody.append(tr);
  }
  if (!rows.length) {
    const cell = el('td',empty,'empty');
    cell.colSpan = tbody.closest('table').tHead.rows[0].cells.length;
    tbody.insertRow().append(cell);
  }
}

export function metrics(container, items) {
  container.replaceChildren();
  for (const [label, value, color] of items) {
    const item = el('div');
    item.append(el('small',label),el('b',value,color));
    container.append(item);
  }
}

export function dropzone(id) {
  const zone = $(id+'-drop');
  const input = $(id === 'video' ? 'media' : 'excel');
  zone.addEventListener('dragover', event => {
    event.preventDefault();
    zone.classList.add('drag');
  });
  zone.addEventListener('dragleave',() => zone.classList.remove('drag'));
  zone.addEventListener('drop', event => {
    event.preventDefault();
    zone.classList.remove('drag');
    if (input.disabled) return;
    const files = event.dataTransfer.files;
    if (files.length === 1) {
      input.files = files;
      input.dispatchEvent(new Event('change'));
    } else {
      notice(id === 'video' ? 'pack-note' : 'account-note','Mỗi lần chỉ chọn một tệp.','bad');
    }
  });
}
