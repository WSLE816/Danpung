"""승인된 최종 ELF에서 별도 제공하는 조각만 비운 중간 LPD1을 만든다."""
import re
import struct
import zlib


# 차량 lp-danpung과 tools/vehicle_port.py의 LPD1 한도.
MAX_STOCK = 8 << 20
MAX_DELTA = 6 << 20
MAX_OUTPUT = 12 << 20
MAX_RAW = 16 << 20


def _ranges(slots, output_length):
    if not isinstance(slots, list) or not slots:
        raise ValueError("하나 이상의 검증된 조각이 필요합니다.")
    ranges = []
    for slot in slots:
        if not isinstance(slot, dict):
            raise ValueError("잘못된 조각 명세입니다.")
        start, hex_data = slot.get("file_offset"), slot.get("fragment_hex")
        if (type(start) is not int or start < 0 or not isinstance(hex_data, str)
                or not hex_data or len(hex_data) % 2 or start > output_length
                or len(hex_data) // 2 > output_length - start or not re.fullmatch(r"[0-9a-fA-F]+", hex_data)):
            raise ValueError("조각의 파일 오프셋, 범위 또는 바이트가 잘못되었습니다.")
        fragment = bytes.fromhex(hex_data)
        ranges.append((start, start + len(fragment), fragment))
    ranges.sort(key=lambda item: item[0])
    if any(a[1] > b[0] for a, b in zip(ranges, ranges[1:])):
        raise ValueError("겹치는 조각 범위입니다.")
    return ranges


def blank_slots(delta: bytes, slots: list[dict], base_md5: str) -> bytes:
    """검증된 최종 조각을 0으로 바꾼다. 원본/최종 전체 지문 검증은 릴리스 조립기가 수행한다.

    diff[i]는 원본 바이트와의 차이다. 그 위치에서 검증한 최종 바이트를 빼면
    순정 입력에 새 델타를 적용할 때 해당 결과가 0이 된다. extra는 리터럴이므로
    명세의 바이트와 직접 비교할 수 있다. base_md5는 0으로 비운 전체 ELF의 MD5다.
    """
    if not isinstance(delta, bytes) or not 52 <= len(delta) <= MAX_DELTA or delta[:4] != b"LPD1":
        raise ValueError("LPD1 헤더 또는 크기가 잘못되었습니다.")
    if not isinstance(base_md5, str) or not re.fullmatch(r"[0-9a-f]{32}", base_md5):
        raise ValueError("중간 출력 MD5가 필요합니다.")
    src_size = struct.unpack_from("<I", delta, 4)[0]
    output_length = struct.unpack_from("<I", delta, 24)[0]
    compression, packed_length = struct.unpack_from("<II", delta, 44)
    if (src_size > MAX_STOCK or output_length > MAX_OUTPUT or compression not in (0, 1)
            or packed_length != len(delta) - 52):
        raise ValueError("LPD1 헤더 값이 유효하지 않습니다.")
    ranges = _ranges(slots, output_length)
    raw = delta[52:]
    if compression:
        inflater = zlib.decompressobj(-15)
        try:
            raw = inflater.decompress(raw, MAX_RAW + 1)
        except zlib.error as exc:
            raise ValueError("LPD1 DEFLATE 오류") from exc
        if len(raw) > MAX_RAW or not inflater.eof or inflater.unused_data or inflater.unconsumed_tail:
            raise ValueError("LPD1 압축 길이 오류")
    if len(raw) < 12:
        raise ValueError("LPD1 본문이 잘렸습니다.")
    count = struct.unpack_from("<I", raw)[0]
    table_end = 4 + count * 12
    if table_end + 8 > len(raw):
        raise ValueError("LPD1 제어표 범위 오류")
    diff_length = struct.unpack_from("<I", raw, table_end)[0]
    diff = table_end + 4
    diff_end = diff + diff_length
    if diff_end + 4 > len(raw):
        raise ValueError("LPD1 diff 범위 오류")
    extra_length = struct.unpack_from("<I", raw, diff_end)[0]
    extra = diff_end + 4
    if extra + extra_length != len(raw):
        raise ValueError("LPD1 extra 범위 오류")

    body = bytearray(raw)
    old = output = index = 0
    for x, y, jump in struct.iter_unpack("<iii", memoryview(raw)[4:table_end]):
        if min(x, y) < 0 or diff + x > diff_end or extra + y > len(raw) or output + x + y > output_length:
            raise ValueError("LPD1 제어 행의 길이 오류")
        for pos, length, literal in ((diff, x, False), (extra, y, True)):
            end = output + length
            while index < len(ranges) and ranges[index][0] < end:
                start, stop, fragment = ranges[index]
                for offset in range(max(start, output), min(stop, end)):
                    at = pos + offset - output
                    expected = fragment[offset - start]
                    if literal or not 0 <= old + offset - output < src_size:
                        if raw[at] != expected:
                            raise ValueError("LPD1 리터럴과 검증한 조각 바이트가 다릅니다.")
                    body[at] = (raw[at] - expected) & 255
                if stop > end:
                    break
                index += 1
            output = end
        old += x + jump
        diff += x
        extra += y
    if diff != diff_end or extra != len(raw) or output != output_length or index != len(ranges):
        raise ValueError("LPD1 데이터·출력 또는 조각 끝 위치가 일치하지 않습니다.")
    compressor = zlib.compressobj(9, zlib.DEFLATED, -15)
    packed = compressor.compress(body) + compressor.flush()
    if len(packed) > MAX_DELTA - 52:
        raise ValueError("중간 LPD1이 엔진 크기 한도를 넘습니다.")
    return delta[:28] + bytes.fromhex(base_md5) + struct.pack("<II", 1, len(packed)) + packed
