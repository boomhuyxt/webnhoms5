import { $, request, post, submit, run, notice, el, icon, size, num, ms, metrics, table, dropzone } from '../js/common.js';

const source = $('source');
const vault = $('vault');
const binary = $('binary');
const player = $('player');
const media = $('media');
const encoded = encodeURIComponent;
const video = name => /\.(mp4|mkv)$/i.test(name);
const download = name => 'resources/cipher/download/' + encoded(name);

function fill(select, files, selected, empty) {
  const old = selected || select.value;
  select.replaceChildren(...files.map(file => new Option(file.fileName,file.fileName)));
  if (!files.length) select.add(new Option(empty,''));
  else if (files.some(file => file.fileName === old)) select.value = old;
}

function mode() {
  const clip = video(source.value);
  binary.disabled = !clip;
  if (!clip) binary.checked = Boolean(source.value);
  $('pack-key').disabled = binary.checked;
  $('pack-button').textContent = binary.checked ? 'Chia và ghép tệp' : 'Đóng gói phim';
  icon($('pack-button'));
}

function choose(name) {
  const isVault = name.endsWith('.vault');
  const field = isVault ? vault : source;
  field.value = name;
  if (!isVault) {
    binary.checked = !video(name);
    mode();
  }
  field.focus();
  field.scrollIntoView({block:'center'});
}

function row(file) {
  const name = file.fileName;
  const title = el('span',name,'filename');
  title.title = name;
  const actions = el('div','','actions');
  const select = el('button','Chọn','small');
  select.addEventListener('click', () => choose(name));
  const link = el('a','','button icon-button');
  link.href = download(name);
  link.download = name;
  link.title = 'Tải ' + name;
  link.setAttribute('aria-label',link.title);
  icon(link,'download');
  actions.append(select,link);
  return [title,file.extension.toUpperCase(),size(file.sizeBytes),actions];
}

export async function loadFiles(selectedSource, selectedVault) {
  const {files} = await request('cipher/files');
  const focus = f => f.fileName === 'sample_cinevault.mp4' || f.fileName === 'sample_cinevault.vault' ? 0 : 1;
  files.sort((a,b) => focus(a) - focus(b));
  const vaults = files.filter(f => f.extension === 'vault');
  fill(source, files.filter(f => f.extension !== 'vault'), selectedSource, 'Tải tệp nguồn lên trước');
  for (const id of ['vault','tcp-vault','rmi-vault','gzip-vault']) {
    fill($(id),vaults,selectedVault,'Chưa có gói .vault');
  }
  $('file-count').textContent = files.length;
  table('files',files.map(row),'Kho đang trống. Chọn tệp nguồn để bắt đầu.');
  mode();
}

source.onchange = () => {
  binary.checked = !video(source.value);
  mode();
  notice('pack-note');
};
binary.onchange = mode;
$('refresh').onclick = () => run($('refresh'),'global-error','Đang tải…',async () => {
  await loadFiles(); notice('global-error');
});

dropzone('video');
media.onchange = async () => {
  const file = media.files[0];
  if (!file) return;
  media.value = '';
  if (!file.size || file.size > 512 * 1024 * 1024) {
    notice('pack-note','Tệp phải có dữ liệu và không vượt quá 512 MiB.', 'bad');
    return;
  }
  const controls = [media, source, vault, $('pack-button'), $('decode').querySelector('button')];
  controls.forEach(node => node.disabled = true);
  notice('pack-note','Đang tải lên ' + file.name + '…');
  try {
    const data = await request('cipher/upload?fileName=' + encoded(file.name), {
      method:'POST', body:file, headers:{'Content-Type':'application/octet-stream'}
    });
    const isVault = data.extension === 'vault';
    if (!isVault) binary.checked = !video(data.fileName);
    await loadFiles(isVault ? null : data.fileName, isVault ? data.fileName : null);
    notice('pack-note', isVault ? 'Đã chọn ' + data.fileName + ' ở phần giải mã.' :
        'Đã tải ' + data.fileName + ' · ' + size(data.sizeBytes), 'good');
  } catch (error) {
    notice('pack-note',error.message,'bad');
  } finally {
    controls.forEach(node => node.disabled = false);
  }
};

function result(data, message) {
  $('result').hidden = false;
  $('result-title').textContent = data.outputFileName;
  icon($('result-title'));
  $('result-file').href = download(data.outputFileName);
  $('result-file').download = data.outputFileName;
  metrics($('result-data'),[
    ['Số mảnh',num(data.totalParts)],['Tổng số byte',num(data.totalBytes)],
    ['Kích thước mảnh','100 byte'],['Thời gian',ms(data.elapsedMs)]
  ]);
  $('result-log').textContent = message;
}

submit('pack','Đang chia tệp và ghép các mảnh…', async data => {
  $('result').hidden = true;
  const copyOnly = binary.checked;
  const response = await post('cipher/pack',{ ...data,mode:copyOnly ? 'binary' : 'pack' });
  const log = copyOnly ? (response.matched ? 'Bản ghép khớp từng byte với tệp gốc.' : 'Bản ghép không khớp.')
      : (response.ack ? 'Đã nhận ACK qua TCP.' : 'Chưa nhận ACK.') +
        (response.multicast ? ' Đã phát 1 gói Multicast.' : '');
  const strategy = response.chunkStrategy === 'PHYSICAL_PARTS' ? 'Tạo và ghép mảnh .part' : 'Xử lý theo luồng';
  result(response, strategy + ' · ' + log + '\nMD5 ' + response.vaultMd5 + ' · CRC32 ' + response.vaultCrc32);
  notice('pack-note',response.warning || log, response.warning || response.matched === false ? 'bad' : 'good');
  await loadFiles(data.fileName,copyOnly ? null : response.outputFileName);
  if (!copyOnly) {
    $('decode-key').value = data.secretKey;
    $('tcp').elements.secretKey.value = data.secretKey;
  }
});

submit('decode','Đang xác thực RMI và giải mã…', async data => {
  $('result').hidden = true;
  player.pause();
  player.removeAttribute('src');
  player.load();
  player.hidden = true;
  $('standby').hidden = false;
  const response = await post('cipher/decode',data);
  result(response,response.rmiResponse);
  $('standby').hidden = true;
  player.hidden = false;
  player.src = 'resources/cipher/stream/' + encoded(response.outputFileName) + '?v=' + Date.now();
  notice('decode-note','Server đã được gọi từ xa. Bấm phát để xem video.', 'good');
  await loadFiles(null,data.fileName);
});
player.addEventListener('error', () => {
  if (player.hasAttribute('src')) notice('decode-note','Trình duyệt chưa phát được định dạng này. Tải kết quả và mở bằng VLC.', 'bad');
});
