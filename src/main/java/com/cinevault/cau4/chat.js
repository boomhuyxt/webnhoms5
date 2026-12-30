import { $, el, notice } from '../js/common.js';

const password = $('chat-password');
const input = $('chat-text');
const send = $('chat-compose').querySelector('button');
const history = $('chat-history');
const empty = $('chat-empty');
let session;
let visible = false;

const encode = text => btoa(String.fromCharCode(...new TextEncoder().encode(text)));
const decode = text => new TextDecoder().decode(Uint8Array.from(atob(text), ch => ch.charCodeAt(0)));

// Cùng giao thức với app Swing. Web chỉ chuyển tiếp một dòng đến ServerSocket của Câu 4.
async function tcp(...fields) {
  let response;
  try {
    response = await fetch('movie-tcp', {
      method: 'POST', headers: {'Content-Type':'application/octet-stream'},
      body: ['MOVIE', ...fields].join('|'), signal: AbortSignal.timeout(10000)
    });
  } catch {
    throw new Error('Không kết nối được máy chủ chat. Hãy kiểm tra mạng.');
  }
  const lines = (await response.text()).trimEnd().split(/\r?\n/);
  const [status, action, value] = lines.shift().split('|');
  if (status === 'NACK') {
    if (action === 'LOGIN_REQUIRED') {
      if (session?.token === fields[1]) lock('Phiên đã hết hạn. Hãy đăng nhập lại.');
      throw new Error('Phiên đã hết hạn.');
    }
    if (action === 'LOGIN_FAILED') throw new Error('Mật khẩu của root chưa đúng.');
    if (action === 'FORBIDDEN') throw new Error('Chỉ tài khoản root được quản lý phòng chat.');
    throw new Error(action);
  }
  if (!response.ok || status !== 'ACK') throw new Error('Máy chủ chưa trả được dữ liệu chat.');
  if (action === 'CHAT' || action === 'PEERS') {
    if (lines.pop() !== 'END') throw new Error('Kết nối bị gián đoạn. Đang thử lại…');
    return lines.map(line => line.split('|'));
  }
  return value;
}

function lock(message = '') {
  clearTimeout(session?.timer);
  session = null;
  password.value = input.value = '';
  $('chat-lock').hidden = $('chat-room').hidden = $('chat-unread').hidden = true;
  $('chat-login').hidden = false;
  $('chat-peers').replaceChildren();
  $('chat-name').textContent = 'Cuộc trò chuyện';
  $('chat-state').textContent = '';
  $('chat-dot').hidden = true;
  history.replaceChildren(empty);
  notice('chat-note');
  notice('chat-login-note',message,'bad');
}

$('chat-login').onsubmit = async event => {
  event.preventDefault();
  const button = event.currentTarget.querySelector('button');
  if (button.disabled) return;
  button.disabled = true;
  notice('chat-login-note','Đang đăng nhập…');
  try {
    const token = await tcp('LOGIN',encode('root'),encode(password.value));
    if (!/^[\w-]{43}$/.test(token)) throw new Error('Máy chủ chưa hỗ trợ đăng nhập.');
    session = {token, peers:[], seen:new Map(), drafts:new Map(), current:null};
    $('chat-login').hidden = true;
    $('chat-lock').hidden = $('chat-room').hidden = false;
    $('chat-no-peers').hidden = false;
    $('chat-count').textContent = '0';
    resetThread(null);
    refresh(session);
  } catch (error) {
    notice('chat-login-note',error.message,'bad');
    password.focus();
  } finally {
    password.value = '';
    button.disabled = false;
  }
};

$('chat-lock').onclick = () => {
  const token = session.token;
  lock();
  tcp('LOGOUT',token).catch(() => {});
  password.focus();
};

function resetThread(peer) {
  history.replaceChildren(empty);
  empty.querySelector('strong').textContent = peer ? 'Chưa có tin nhắn' : 'Đang chờ Client';
  empty.querySelector('p').textContent = peer ? 'Gửi lời chào để bắt đầu cuộc trò chuyện.'
    : 'Đăng nhập vào app Client cùng máy chủ. Tên tài khoản sẽ xuất hiện trong danh sách.';
  input.value = session.drafts.get(peer?.id) || '';
  input.disabled = !peer;
  updateSend();
}

function selectPeer(peer) {
  if (session.current?.id !== peer.id) {
    if (session.current) session.drafts.set(session.current.id,input.value);
    session.current = {id:peer.id, after:0};
    resetThread(peer);
    renderPeers(session);
    refresh(session);
  }
  input.focus();
}

function renderPeers(s) {
  const unread = peer => peer.incoming > (s.seen.get(peer.id) || 0);
  $('chat-unread').hidden = !s.peers.some(unread);
  if (!visible) return;
  const selected = s.peers.find(peer => peer.id === s.current?.id);
  if (selected) {
    $('chat-name').textContent = '#' + selected.id + ' · ' + selected.name;
    $('chat-state').textContent = selected.online ? 'Trực tuyến' : 'Ngoại tuyến';
    $('chat-dot').hidden = false;
    $('chat-dot').className = selected.online ? 'dot on' : 'dot';
  }
  const state = JSON.stringify(s.peers.map(p => [p.id, p.last, p.online, unread(p), p === selected]));
  if (state === s.rendered) return;
  s.rendered = state;
  $('chat-count').textContent = s.peers.length;
  $('chat-no-peers').hidden = !!s.peers.length;
  const list = $('chat-peers');
  const focused = document.activeElement?.dataset.peer;
  const buttons = s.peers.map(peer => {
    const button = el('button','','chat-peer');
    button.dataset.peer = peer.id;
    button.setAttribute('aria-pressed',String(peer === selected));
    const initials = peer.name.split(/\s+/).slice(-2).map(w => [...w][0]).join('').toUpperCase();
    const avatar = el('span',initials,'chat-avatar');
    avatar.setAttribute('aria-hidden','true');
    if (peer.online) avatar.append(el('i','','dot on'));
    const label = el('span','','chat-peer-text');
    button.title = '#' + peer.id + ' · ' + peer.name;
    label.append(el('b',button.title),el('small',peer.preview || 'Chưa có tin nhắn'));
    button.append(avatar,label);
    if (unread(peer)) {
      const dot = el('span','','chat-new');
      dot.setAttribute('aria-label','Tin nhắn mới');
      button.append(dot);
    }
    button.onclick = () => selectPeer(peer);
    return button;
  });
  list.replaceChildren(...buttons);
  if (focused) buttons.find(b => b.dataset.peer === focused)?.focus({preventScroll:true});
}

function appendMessages(thread, rows) {
  const nearBottom = history.scrollHeight - history.scrollTop - history.clientHeight < 60;
  if (rows.length) empty.remove();
  for (const [,id,stamp,from,text] of rows) {
    const mine = from === 'SERVER';
    const div = el('div','',mine ? 'chat-msg mine' : 'chat-msg');
    const time = new Date(Number(stamp));
    const info = el('small',(mine ? 'Bạn' : 'Client') + ' · ' +
      time.toLocaleTimeString('vi-VN',{hour:'2-digit',minute:'2-digit'}));
    info.title = time.toLocaleString('vi-VN');
    div.append(info,el('p',decode(text)));
    history.append(div);
    thread.after = Number(id);
    if (history.childElementCount > 100) history.firstElementChild.remove();
  }
  if (nearBottom || thread.scroll) history.scrollTop = history.scrollHeight;
  thread.scroll = false;
  session.seen.set(thread.id,thread.after);
}

async function refresh(s) {
  if (!s || s !== session) return;
  clearTimeout(s.timer);
  if (s.loading) {
    s.again = true;
    return;
  }
  s.loading = true;
  try {
    const peers = await tcp('PEERS',s.token);
    if (s !== session) return;
    s.peers = peers.map(([,id,name,online,last,incoming,preview]) => ({
      id, name:decode(name), online:online === '1', last:Number(last), incoming:Number(incoming), preview:decode(preview)
    })).sort((a,b) => b.last - a.last || b.online - a.online || a.id - b.id);
    if (s.current && !s.peers.some(p => p.id === s.current.id)) {
      s.drafts.set(s.current.id,input.value);
      s.current = null;
      resetThread(null);
    }
    if (visible && !s.current && s.peers.length) {
      s.current = {id:s.peers[0].id, after:0};
      resetThread(s.peers[0]);
    }
    renderPeers(s);
    const thread = s.current;
    const peer = s.peers.find(p => p.id === thread?.id);
    if (visible && peer && peer.last > thread.after) {
      const rows = await tcp('THREAD',s.token,thread.id,thread.after);
      if (s !== session || s.current !== thread || !visible) return;
      appendMessages(thread,rows);
      renderPeers(s);
    }
    if (!s.sendError) notice('chat-note');
  } catch (error) {
    if (s === session) notice('chat-note',error.message,'bad');
  } finally {
    s.loading = false;
    if (s === session) {
      s.timer = setTimeout(() => refresh(s),s.again ? 0 : visible ? 1300 : 4500);
      s.again = false;
    }
  }
}

function updateSend() {
  send.disabled = !session?.current || session.sending || !input.value.trim();
}
input.oninput = updateSend;
$('chat-compose').onsubmit = async event => {
  event.preventDefault();
  const s = session;
  const thread = s?.current;
  const draft = input.value;
  if (!thread || send.disabled) return;
  s.sending = true;
  updateSend();
  try {
    await tcp('REPLY',s.token,thread.id,encode(draft));
    if (s !== session) return;
    if (s.current.id === thread.id && input.value === draft) input.value = '';
    if (s.drafts.get(thread.id) === draft) s.drafts.delete(thread.id);
    thread.scroll = true;
    s.sendError = false;
    refresh(s);
  } catch (error) {
    if (s === session) {
      s.sendError = true;
      notice('chat-note',error.message,'bad');
    }
  } finally {
    if (s === session) {
      s.sending = false;
      updateSend();
      input.focus();
    }
  }
};

export function showChat(active) {
  visible = active;
  if (!active) password.value = '';
  if (active) refresh(session);
}
