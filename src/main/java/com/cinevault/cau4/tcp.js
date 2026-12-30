import { $, request, post, submit, notice, ms } from '../js/common.js';

export async function logs() {
  const data = await request('tcp-log/logs');
  $('line-count').textContent = data.totalLines;
  $('tcp-lines').textContent = data.lines.reverse().join('\n\n') || 'Chưa có bản tin TCP.';
}

submit('tcp','Đang gửi tới máy chủ TCP…', async data => {
  const result = await post('tcp-log/send', data);
  notice('tcp-note',(result.serverResponse || result.errorMessage) + '\n' +
    'MD5 ' + result.vaultMd5 + ' · CRC32 ' + result.vaultCrc32 + ' · ' + ms(result.roundTripMs),
    result.acknowledged && result.checksumValid ? 'good' : 'bad');
  await logs();
});

submit('tcp-text','Đang gửi văn bản…', async data => {
  const result = await post('tcp-log/text',data);
  notice('tcp-text-note',result.reply,'good');
  await logs();
});
