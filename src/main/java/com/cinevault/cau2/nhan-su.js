import { $, request, post, submit, notice, size, table, dropzone } from '../js/common.js';

function staff(rows) {
  $('staff-count').textContent = rows.length;
  $('exports').hidden = !rows.length;
  table('staff',rows.map(row => [row.stt,row.fullName,row.pass,row.role]), 'Chưa có tài khoản trong cơ sở dữ liệu.');
}

export async function loadStaff() {
  staff((await request('employees')).employees);
}

const employeePwd = $('employee-pass');
function showEmployeePassword(visible) {
  employeePwd.type = visible ? 'text' : 'password';
  $('toggle-employee-pass').setAttribute('aria-pressed',String(visible));
  $('toggle-employee-pass').setAttribute('aria-label',visible ? 'Ẩn mật khẩu' : 'Hiện mật khẩu');
}
$('toggle-employee-pass').addEventListener('click',() => showEmployeePassword(employeePwd.type === 'password'));

submit('employee', 'Đang lưu vào MySQL…', async (data, form) => {
  const result = await post('employees', data);
  staff(result.employees);
  form.reset();
  showEmployeePassword(false);
  notice('employee-note', 'Đã lưu ' + result.record.fullName + ' (STT / Mã NV: ' + result.record.stt + ') vào bảng MySQL nhom5.taikhoan.', 'good');
});

const input = $('excel');
const pwd = $('admin-pass');
const label = $('excel-label').textContent;
const hint = $('excel-size').textContent;
dropzone('excel');

function displayFile(file) {
  $('excel-label').textContent = file?.name || label;
  $('excel-size').textContent = file ? size(file.size) + ' · Nhấn để chọn lại' : hint;
  $('remove-excel').hidden = !file;
  if (!file) input.value = '';
}

input.addEventListener('change', () => {
  const file = input.files[0];
  notice('account-note');
  if (file && (!/\.xlsx?$/i.test(file.name) || file.size > 2*1024*1024 || !file.size)) {
    displayFile(null);
    notice('account-note', 'Chọn tệp .xlsx hoặc .xls có dữ liệu, tối đa 2 MB.', 'bad');
    return;
  }
  displayFile(file);
});

$('remove-excel').addEventListener('click', () => {
  displayFile(null);
  pwd.value = '';
  notice('account-note');
  input.focus();
});

function showPassword(visible) {
  pwd.type = visible ? 'text' : 'password';
  $('toggle-secret').setAttribute('aria-pressed',String(visible));
  $('toggle-secret').setAttribute('aria-label',visible ? 'Ẩn mật khẩu' : 'Hiện mật khẩu');
}

$('toggle-secret').addEventListener('click',() => showPassword(pwd.type === 'password'));

submit('accounts', 'Đang kiểm tra Excel và tạo tài khoản. Hãy giữ trang này mở…', async ({excel}) => {
  const bytes = new TextEncoder().encode('root:' + pwd.value);
  const authorization = 'Basic ' + btoa(String.fromCharCode(...bytes));
  bytes.fill(0);
  pwd.value = '';
  showPassword(false);
  const controls = [input, pwd, $('remove-excel'), $('toggle-secret')];
  controls.forEach(node => node.disabled = true);
  try {
    const result = await request('accounts/import?fileName=' + encodeURIComponent(excel.name), {
      method:'POST',
      headers:{'Content-Type':'application/octet-stream', 'Authorization':authorization},
      body:excel
    });
    displayFile(null);
    await loadStaff();
    notice('account-note','Đã tạo ' + result.created + ' tài khoản trong MySQL.\n' + result.usernames.join(', ') +
        '\nCó thể đăng nhập ngay trên app bằng mật khẩu trong Excel.', 'good');
  } finally {
    controls.forEach(node => node.disabled = false);
  }
}, 'account-note');
