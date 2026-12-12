import { describe, expect, it } from 'vitest'
import { MAX_BYTES_PER_BATCH, MAX_FILES_PER_BATCH, planBatches } from '../upload-batches'

const KB = 1024
const MB = 1024 * 1024

function makeFile(name: string, size: number): File {
  const file = new File(['x'], name)
  Object.defineProperty(file, 'size', { value: size })
  return file
}

function batchSizes(batches: ReturnType<typeof planBatches>): number[] {
  return batches.map((batch) => batch.files.length)
}

describe('planBatches', () => {
  it('splitsByCountLimit', () => {
    const files = Array.from({ length: 25 }, (_, i) => makeFile(`f${i}.bin`, KB))

    const batches = planBatches(files, files.map((file) => file.name))

    expect(MAX_FILES_PER_BATCH).toBe(10)
    expect(batchSizes(batches)).toEqual([10, 10, 5])
  })

  it('splitsByByteLimit', () => {
    const files = Array.from({ length: 3 }, (_, i) => makeFile(`f${i}.bin`, 4 * MB))

    expect(batchSizes(planBatches(files, files.map((file) => file.name)))).toEqual([2, 1])
  })

  it('isolatesLargeSingleFile', () => {
    const files = [
      makeFile('big.bin', 12 * MB),
      ...Array.from({ length: 5 }, (_, i) => makeFile(`f${i}.bin`, 2.25 * MB)),
    ]

    // 12MB 独立成批；4×2.25MB 恰好等于 9MB 进同一批，第 5 个另起一批
    expect(batchSizes(planBatches(files, files.map((file) => file.name)))).toEqual([1, 4, 1])
  })

  it('keepsExactByteLimitInOneBatch', () => {
    const files = [makeFile('a.bin', 4.5 * MB), makeFile('b.bin', 4.5 * MB)]

    expect(4.5 * MB * 2).toBe(MAX_BYTES_PER_BATCH)
    expect(batchSizes(planBatches(files, files.map((file) => file.name)))).toEqual([2])
  })

  it('singleFileAtExactLimitIsIsolated', () => {
    const files = [
      makeFile('limit.bin', MAX_BYTES_PER_BATCH),
      makeFile('small1.bin', KB),
      makeFile('small2.bin', KB),
    ]

    expect(batchSizes(planBatches(files, files.map((file) => file.name)))).toEqual([1, 2])
  })

  it('handlesEmptyInput', () => {
    expect(planBatches([], [])).toEqual([])
  })

  it('preservesPathPairing', () => {
    const files = [
      makeFile('a.txt', KB),
      makeFile('b.txt', KB),
      makeFile('c.txt', 5 * MB),
      makeFile('d.txt', 5 * MB),
    ]
    const paths = ['dir/a.txt', 'dir/b.txt', 'dir/c.txt', 'dir/d.txt']

    const batches = planBatches(files, paths)

    expect(batches.flatMap((batch) => batch.paths)).toEqual(paths)
    for (const batch of batches) {
      expect(batch.files).toHaveLength(batch.paths.length)
      batch.paths.forEach((path, index) => {
        expect(path.endsWith(batch.files[index].name)).toBe(true)
      })
    }
  })
})
