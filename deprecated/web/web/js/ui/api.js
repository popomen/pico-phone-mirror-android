// PicoPhone Mirror — REST API Client strictly conforming to docs/CONTRACT.md Section 3

async function requestJson(url, options = {}) {
  const init = {
    headers: {
      Accept: 'application/json',
      ...(options.body && typeof options.body === 'string'
        ? { 'Content-Type': 'application/json' }
        : {}),
      ...(options.headers || {}),
    },
    ...options,
  };

  let res;
  try {
    res = await fetch(url, init);
  } catch (err) {
    throw new Error(`无法连接到本地镜像服务：${err.message || '网络异常'}`);
  }

  let data = null;
  try {
    data = await res.json();
  } catch {
    if (!res.ok) {
      throw new Error(`服务返回异常状态 (${res.status})`);
    }
    return { ok: true };
  }

  if (!res.ok || data?.ok === false) {
    throw new Error(data?.error || `请求失败 (${res.status})`);
  }
  return data;
}

export const api = {
  getHealth() {
    return requestJson('/api/health');
  },

  getDevices() {
    return requestJson('/api/devices');
  },

  getMdns() {
    return requestJson('/api/mdns');
  },

  refreshMdns() {
    return requestJson('/api/mdns/refresh', { method: 'POST' });
  },

  pair({ host, port, code }) {
    return requestJson('/api/pair', {
      method: 'POST',
      body: JSON.stringify({ host, port: Number(port), code: String(code).trim() }),
    });
  },

  connect({ host, port, alias }) {
    return requestJson('/api/connect', {
      method: 'POST',
      body: JSON.stringify({
        host,
        port: Number(port),
        ...(alias ? { alias: alias.trim() } : {}),
      }),
    });
  },

  disconnect(serial) {
    return requestJson('/api/disconnect', {
      method: 'POST',
      body: JSON.stringify({ serial }),
    });
  },

  getProfiles() {
    return requestJson('/api/profiles');
  },

  updateProfile(id, payload) {
    return requestJson(`/api/profiles/${encodeURIComponent(id)}`, {
      method: 'PUT',
      body: JSON.stringify(payload),
    });
  },

  deleteProfile(id) {
    return requestJson(`/api/profiles/${encodeURIComponent(id)}`, {
      method: 'DELETE',
    });
  },

  enableTcpip(serial, port = 5555) {
    return requestJson(`/api/devices/${encodeURIComponent(serial)}/tcpip`, {
      method: 'POST',
      body: JSON.stringify({ port: Number(port) }),
    });
  },

  getDeviceInfo(serial) {
    return requestJson(`/api/devices/${encodeURIComponent(serial)}/info`);
  },

  /**
   * Push binary file via XMLHttpRequest so UI can display smooth upload progress.
   * Matches CONTRACT.md: POST /api/devices/:serial/push with X-File-Name & application/octet-stream
   */
  pushFile(serial, file, onProgress) {
    return new Promise((resolve, reject) => {
      const xhr = new XMLHttpRequest();
      const url = `/api/devices/${encodeURIComponent(serial)}/push`;
      xhr.open('POST', url, true);
      xhr.setRequestHeader('Content-Type', 'application/octet-stream');
      xhr.setRequestHeader('X-File-Name', encodeURIComponent(file.name));

      xhr.upload.onprogress = (ev) => {
        if (ev.lengthComputable && typeof onProgress === 'function') {
          onProgress(Math.min(100, Math.round((ev.loaded / ev.total) * 100)));
        }
      };

      xhr.onerror = () => reject(new Error('文件传输中断，请检查连接'));
      xhr.onabort = () => reject(new Error('文件传输已取消'));
      xhr.onload = () => {
        let data = null;
        try {
          data = JSON.parse(xhr.responseText || '{}');
        } catch {
          data = null;
        }
        if (xhr.status >= 200 && xhr.status < 300 && data?.ok !== false) {
          resolve(data || { ok: true, remotePath: `/sdcard/Download/${file.name}`, size: file.size });
        } else {
          reject(new Error(data?.error || `文件发送失败 (${xhr.status})`));
        }
      };

      xhr.send(file);
    });
  },
};
