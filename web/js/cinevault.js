import { $, el, icon, notice, request, run } from './common.js';
import { loadFiles } from '../cau1/phim.js';
import { loadStaff } from '../cau2/nhan-su.js';
import '../cau3/suat-tai.js';
import { logs } from '../cau4/tcp.js';
import { showChat } from '../cau4/chat.js';
import { multicast } from '../cau5/multicast.js';
import { rmi } from '../cau6/rmi.js';
import './do-dac.js';

for (const [id,action] of [['logs-refresh',logs],['mc-refresh',multicast],['rmi-refresh',rmi]]) {
  $(id).onclick = () => run($(id),'global-error','Đang tải…',async () => {
    await action();
    notice('global-error');
  });
}

const themeKey = 'cinevault-theme';
const themeButton = $('theme-toggle');
const themeMeta = document.querySelector('meta[name="theme-color"]');

function applyTheme(theme, persist = true) {
  const mode = theme === 'light' ? 'light' : 'dark';
  const isDark = mode === 'dark';
  document.documentElement.dataset.theme = mode;
  if (themeMeta) themeMeta.content = isDark ? '#0c111b' : '#f3f6fb';
  if (persist) {
    try { localStorage.setItem(themeKey, mode); } catch {}
  }
  const actionLabel = isDark ? 'Chuyển sang giao diện sáng' : 'Chuyển sang giao diện tối';
  themeButton.setAttribute('aria-label', actionLabel);
  themeButton.title = actionLabel;
  themeButton.replaceChildren(el('span', isDark ? 'Sáng' : 'Tối', 'theme-label'));
  icon(themeButton, isDark ? 'sun' : 'moon');
}

applyTheme(document.documentElement.dataset.theme, false);
themeButton.onclick = () => applyTheme(document.documentElement.dataset.theme === 'dark' ? 'light' : 'dark');
window.addEventListener('storage', event => {
  if (event.key === themeKey && (event.newValue === 'light' || event.newValue === 'dark')) {
    applyTheme(event.newValue, false);
  }
});

document.querySelectorAll('[data-icon]').forEach(node => icon(node));
const pages = Array.from(document.querySelectorAll('main > section'));
const links = Array.from(document.querySelectorAll('nav a'));
let active = '';
let timer;

function menu(open) {
  document.body.classList.toggle('nav-open',open);
  $('shade').hidden = !open;
  $('menu').setAttribute('aria-expanded',String(open));
  if (open) links.find(a => a.hasAttribute('aria-current'))?.focus();
}
$('menu').onclick = () => menu($('shade').hidden);
$('shade').onclick = () => menu(false);
document.addEventListener('keydown', event => {
  if (event.key === 'Escape' && !$('shade').hidden) {
    menu(false);
    $('menu').focus();
  }
});
for (const link of links) link.addEventListener('click',() => menu(false));

async function db() {
  try {
    const result = await request('db');
    $('db-label').textContent = 'MySQL · ' + result.database;
    $('db-dot').className = 'dot on';
  } catch {
    $('db-label').textContent = 'MySQL mất kết nối';
    $('db-dot').className = 'dot off';
  }
}

async function navigate() {
  clearInterval(timer);
  menu(false);
  const key = location.hash.slice(1);
  const hash = key === 'tai-khoan' ? 'cau2' : key;
  const page = pages.find(s => s.id === hash) || pages[0];
  if (active === 'cau2' && page.id !== 'cau2') {
    $('admin-pass').value = '';
    if ($('admin-pass').type === 'text') $('toggle-secret').click();
    $('employee-pass').value = '';
    if ($('employee-pass').type === 'text') $('toggle-employee-pass').click();
  }
  if (active === 'cau1' && page.id !== 'cau1') $('player').pause();
  active = page.id;
  pages.forEach(s => s.hidden = s !== page);
  links.forEach(a => {
    if (a.hash === '#' + active) a.setAttribute('aria-current','page');
    else a.removeAttribute('aria-current');
  });
  $('where').textContent = active === 'do-dac' ? 'Chủ đề 5' : active === 'chat' ? 'Câu 4' : 'Câu ' + active.slice(-1);
  showChat(active === 'chat');
  $('lesson').textContent = page.dataset.lesson;
  $('shortcut').hidden = active === 'cau2';
  $('template-top').hidden = active !== 'cau2';
  document.title = page.querySelector('h1').textContent + ' · CineVault Transfer';
  window.scrollTo(0,0);
  notice('global-error');
  db();
  if (key === 'tai-khoan') $('excel').focus({preventScroll:true});
  if (active === 'cau4' || active === 'cau5') {
    timer = setInterval(async () => {
      if (document.hidden) return;
      try {
        if (active === 'cau4' && $('auto-log').checked) await logs();
        if (active === 'cau5') await multicast();
      } catch { clearInterval(timer); }
    },2400);
  }
  try {
    if (['cau1','cau4','cau6','do-dac'].includes(page.id)) await loadFiles();
    if (page.id === 'cau2') await loadStaff();
    if (page.id === 'cau4') await logs();
    if (page.id === 'cau5') await multicast();
    if (page.id === 'cau6') await rmi();
  } catch (error) {
    notice('global-error',error.message,'bad');
  }
}

window.addEventListener('hashchange',navigate);
navigate();
