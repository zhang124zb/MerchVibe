import assert from 'node:assert/strict'
import { spawnSync } from 'node:child_process'

const executable = process.env.STUDIO_FFMPEG_BIN || 'ffmpeg'

export function posterFixtureAvailable() {
  const probe = spawnSync(executable, ['-version'], { timeout: 4000, windowsHide: true, stdio: 'ignore' })
  if (probe.status !== 0 && process.env.STUDIO_FFMPEG_BIN) throw new Error('Configured fixture FFmpeg is unavailable')
  return probe.status === 0
}

export function videoSegmentFfmpeg() {
  const binary = process.env.STUDIO_VIDEO_EDIT_FFMPEG_BIN || 'ffmpeg'
  const encoders = spawnSync(binary, ['-hide_banner', '-encoders'], { timeout: 4000, windowsHide: true, encoding: 'utf8' })
  return encoders.status === 0 && /\blibx264\b/.test(encoders.stdout) ? binary : null
}

function ffmpeg(args, input, binary = executable) {
  const result = spawnSync(binary, ['-hide_banner', '-loglevel', 'error', '-nostdin', ...args],
    { input, timeout: 10_000, windowsHide: true, maxBuffer: 2 * 1024 * 1024 })
  assert.equal(result.status, 0, result.error?.message || result.stderr?.toString('utf8'))
  return result.stdout
}

export function syntheticVideo(path, duration = 2, binary = executable) {
  ffmpeg(['-f', 'lavfi', '-i', `color=c=yellow:s=320x180:r=30:d=${duration}`,
    '-vf', "drawbox=color=black:t=fill:enable='lt(t,0.65)'", '-an', '-c:v', 'mpeg4',
    '-q:v', '4', '-threads', '1', '-pix_fmt', 'yuv420p', '-movflags', '+faststart', path], undefined, binary)
}

export async function verifyVideoPosters({ user, other, guest, completed, markLegacy, startWorker, stop, wait, expire, evicted }) {
  const legacy = await completed()
  markLegacy(legacy)
  const current = await completed()
  const ids = [legacy, current]
  const task = id => user('/generation/tasks/' + id)
  const route = id => '/generation/tasks/' + id + '/poster'
  const before = await user('/wallet')
  for (const id of ids) {
    const pending = await task(id)
    assert.equal(pending.status, 'SUCCEEDED')
    assert.equal(pending.posterPending, true)
    await user(route(id), { status: 404 })
  }
  const worker = startWorker(executable)
  try {
    for (const id of ids) {
      await wait(async () => (await task(id)).posterUrl === '/api/v1' + route(id), 'retained video poster')
      const jpeg = await user(route(id), { status: 200, raw: true })
      assert.match(jpeg.headers.get('content-type') || '', /^image\/jpeg/)
      assert.match(jpeg.headers.get('cache-control') || '', /no-store/i)
      assert.deepEqual(jpeg.bytes.subarray(0, 3), Buffer.from([0xff, 0xd8, 0xff]))
      const pixel = ffmpeg(['-f', 'image2pipe', '-c:v', 'mjpeg', '-i', 'pipe:0',
        '-vf', 'scale=1:1', '-frames:v', '1', '-f', 'rawvideo', '-pix_fmt', 'rgb24', 'pipe:1'], jpeg.bytes)
      assert.equal(pixel.length, 3)
      assert.ok(pixel[0] > 150 && pixel[1] > 150, 'Poster should skip the black introduction')
      await other(route(id), { status: 404 })
      await guest(route(id), { status: 401 })
    }

    await user('/generation/tasks/' + legacy + '/media', { method: 'DELETE', status: 200 })
    expire(current)
    for (const id of ids) {
      assert.equal((await task(id)).status, 'SUCCEEDED')
      assert.ok(!(await task(id)).posterUrl)
      await user(route(id), { status: 404 })
      await user('/generation/tasks/' + id + '/media/0', { status: 404 })
    }
    await wait(() => ids.every(evicted), 'poster files cleaned with their videos')
    assert.deepEqual(await user('/wallet'), before)
  } finally {
    await stop(worker)
  }
}
