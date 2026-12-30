import { $, post, submit, notice, table, ms, num, metrics } from './common.js';

const timing = stats => [ms(stats.minMs),ms(stats.medianMs),ms(stats.maxMs)];
const kib = bytes => num(bytes/1024,2) + ' KiB';
submit('formats','Đang ghi và đọc lại ba định dạng…',async fields => {
  $('formats-table').hidden = true;
  const data = await post('benchmarks/format',fields);
  table('format-rows',Object.entries(data.metrics).map(([name,stats]) =>
    [name,kib(stats.fileBytes),...timing(stats),stats.dataMatched ? 'Khớp' : 'Sai']));
  $('formats-table').hidden = false;
  notice('formats-note',num(data.recordCount) + ' bản ghi · ' + data.measuredRuns +
    ' lần đo mỗi định dạng · Có tính thời gian đọc tệp.', 'good');
});

submit('gzip','Đang nén, giải nén và đối chiếu từng byte…',async fields => {
  $('gzip-table').hidden = true;
  const {gzip,batch} = await post('benchmarks/gzip-batch',fields);
  table('gzip-rows',[
    ['Nén GZIP',kib(gzip.compressedBytes),...timing(gzip.compressTiming)],
    ['Giải nén',kib(gzip.originalBytes),...timing(gzip.decompressTiming)],
    ['Ghi trực tiếp 100 byte',kib(batch.dataBytes),...timing(batch.directTiming)],
    ['Ghi đệm 64 KiB',kib(batch.dataBytes),...timing(batch.bufferedTiming)]
  ]);
  $('gzip-table').hidden = false;
  notice('gzip-note','Kích thước sau nén bằng ' + num(gzip.sizeRatioPercent,2) +
    '% bản gốc. Tỉ số thời gian ghi trực tiếp / ghi đệm bằng ' + num(batch.speedupRatio,2) +
    '. Tệp khôi phục khớp từng byte.','good');
});

function bandwidth() {
  const bytes = $('payload').valueAsNumber;
  const n = $('receivers').valueAsNumber;
  if (!Number.isFinite(n + bytes) || !$('payload').checkValidity() || !$('receivers').checkValidity()) {
    $('bandwidth').replaceChildren();
    return;
  }
  metrics($('bandwidth'),[
    ['TCP riêng lẻ',num(bytes*n) + ' byte'],
    ['Multicast',num(bytes) + ' byte'],
    ['Giảm lượng gửi',num(100*(1-1/n),2) + '%','good-text']
  ]);
}
$('payload').oninput = $('receivers').oninput = bandwidth;
bandwidth();
