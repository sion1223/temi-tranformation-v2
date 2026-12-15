"""Create a self-contained supplier kit with quantities, previews and checks."""
import csv
import hashlib
import html
import json
import shutil
import zipfile
from pathlib import Path

import manifold3d as md
import numpy as np
import trimesh

ROOT = Path(__file__).resolve().parent
OUT = ROOT / 'print_ready'
manifest = json.loads((OUT / 'print_manifest.json').read_text(encoding='utf-8'))
validation = json.loads((ROOT / 'validation/geometry.json').read_text(encoding='utf-8'))
assert validation['pass'], 'Geometry validation must pass before packaging'
rows = manifest['parts']
for folder in ('reference', 'validation', 'source', 'FIT_TEST_ONLY'):
    (OUT / folder).mkdir(exist_ok=True)
shutil.copy2(ROOT / 'r3_lift_dual_internal_slide.blend', OUT / 'reference/r3_lift_dual_internal_slide.blend')
shutil.copy2(ROOT / 'validation/geometry.json', OUT / 'validation/geometry.json')
for file in ('kinematics.py', 'profile_drive.py', 'build_dual_slide.py', 'validate_dual_slide.py', 'render_dual_slide.py', 'package_dual_slide.py'):
    shutil.copy2(ROOT / file, OUT / 'source' / file)
(OUT / 'source/REBUILD_NOTE.txt').write_text('Blender 4.5.3, NumPy 1.26.4, trimesh 4.7.4, manifold3d 3.2.1, networkx 3.5, Pillow 11.3.0.\nThese scripts reproduce the workspace build with its original sibling R3-LIFT source.\nSource Blender SHA-256: '+manifest['source_sha256']+'\nThe STL and included Blender models open without these Python libraries.\n', encoding='utf-8')

# A shortened, fully closed copy of the actual production hinge for a first
# fit trial. It is explicitly excluded from the 145-piece production order.
row = next(r for r in rows if r['id'] == 'P06')
mesh = trimesh.load_mesh(OUT / 'STL_print' / row['file'], process=True)
solid = md.Manifold(md.Mesh(np.asarray(mesh.vertices, np.float32), np.asarray(mesh.faces, np.uint32)))
length_axis = int(mesh.extents.argmax())
size = mesh.extents + 2
origin = [-1., -1., -1.]
size[length_axis], origin[length_axis] = 301/18*4, 0
solid ^= md.Manifold.cube(size).translate(origin)
data = solid.to_mesh()
coupon = trimesh.Trimesh(np.asarray(data.vert_properties)[:, :3], np.asarray(data.tri_verts), process=True)
coupon.merge_vertices(digits_vertex=5)
coupon.update_faces(coupon.nondegenerate_faces())
coupon.remove_unreferenced_vertices()
coupon.apply_translation(-coupon.bounds[0])
assert coupon.is_watertight and coupon.volume > 0 and len(coupon.split()) == 1
coupon_path = OUT / 'FIT_TEST_ONLY/T01_short_hinge_slat.stl'
coupon.export(coupon_path)
check = trimesh.load_mesh(coupon_path, process=True)
assert check.is_watertight and check.is_winding_consistent and len(check.split()) == 1
(OUT / 'FIT_TEST_ONLY/READ_FIRST.txt').write_text('선행 맞춤 시험용입니다. 본체 발주 145개에는 포함되지 않습니다.\nT01_short_hinge_slat.stl 3개: 실제 P06 힌지 조각을 약 66.889 mm로 줄인 시험편입니다.\nØ1.2 mm 금속 핀 약 75 mm 4개로 3개를 연결해 굽힘과 마찰을 먼저 확인하세요.\n필요하면 본 발주 P08 롤러 8개와 P09 구동 휠 1개를 먼저 출력해 축/치형 맞춤도 확인하세요.\n시험편 통과 뒤 P06 원길이 301 mm 1개의 휨과 핀 삽입을 확인하고 나머지 수량을 출력하세요.\n이 파일을 본체 조립에 사용하지 마세요.\n', encoding='utf-8')

hardware = [
    ['M-SL/R', '덮개 감속모터', 2, 'Pololu #3046, 1000:1 HPCB 12 V, Ø3 D축', 'https://www.pololu.com/product/3046/specs', '전면 M1.6 구멍 중심 간격 9 mm. 모터와 축은 구입품.'],
    ['PIN', '힌지 금속 핀', 46, '스테인리스 정밀 원봉 Ø1.2 × 316 mm', '', '조별 23개. 직선도·면취·버 제거. Ø1.5 힌지 구멍에 삽입.'],
    ['HM', '모터 체결 나사', 4, 'M1.6 × 4, 머리 외경 ≤3.2 mm / 높이 ≤1.2 mm', '', 'P04 앞면 Ø3.3 × 1.2 깊이 자리. 모터 나사 물림 약 2.2 mm; 납품 모터 허용 깊이에 맞춰 조절.'],
    ['HT', '가이드 고정 나사', 22, 'M2 × 6, 낮은 머리, 머리 높이 ≤2 mm', '', 'P04 11개 + P05 11개. 케이스 Ø1.6 예비홀은 출력 후 M2 탭/적합 체결 방식 마감.'],
    ['HC', '구동 휠 덮개 나사', 8, 'M2 × 5, 낮은 머리', '', 'P10 각 4개. 회전체와 접촉하지 않게 체결.'],
    ['LIFT', '기존 R3 리프트 기구', '1세트', 'PQ12-100-12-S, 금속 적재판·프레임·가이드·베어링·로드셀 등', '', '기존 R3-LIFT 재사용. 회로·금속품은 출력 목록에 없음.'],
    ['CONTROL', '자동 구동용 제어 및 감지', '별도', '좌우 독립 양방향 DC 구동 2채널 + 각 덮개 열림/닫힘 감지 + 걸림 정지', '', '회로·배선·센서 브래킷·펌웨어는 이 STL 패키지에서 설계/제작하지 않음. 전원만 연결해 자동 왕복하는 완제품이 아님.'],
]
with (OUT / 'PURCHASED_HARDWARE.csv').open('w', newline='', encoding='utf-8-sig') as handle:
    writer = csv.writer(handle)
    writer.writerow(['ID', '품명', '수량', '규격', '제조사자료', '비고'])
    writer.writerows(hardware)

table = '\n'.join('| '+' | '.join([r['id'], r['name_ko'], str(r['quantity']), ' × '.join(f'{v:g}' for v in r['dimensions_mm']), f"[STL](STL_print/{r['file']})"])+' |' for r in rows)
readme = f'''# R3 LIFT — 좌우 내부 수납형 전동 덮개 / 위탁 출력 전달서

**시제품 출력 발주: STL 10종, 총 145개로 상자 1세트와 덮개 2조를 조립합니다. 단위 mm / 배율 100%.**

![설계 미리보기](preview/00_overview.png)

## 변경한 구조

덮개 두 조가 중앙에서 좌우로 이동하고, 앞뒤 가이드를 따라 90° 굽어 양쪽 벽 안의 포켓으로 내려갑니다. 덮개 한 조는 힌지 슬랫 22개로 연결됩니다. 딱딱한 판 2장을 상자 밖으로 빼는 구조가 아닙니다. 좌우 모두 닫힘부터 열림까지 상자 외형 안에 머뭅니다.

전면 양끝에 12 V 감속모터를 각 1개 두고, Ø3 D축에 끼운 구동 휠이 앞쪽 힌지 롤러를 밀어 덮개를 이동시킵니다. 구동 휠의 치형에는 직선↔곡선 이행 구간의 롤러 경로를 반영했습니다. 뒤쪽 롤러는 같은 경로의 가이드를 따라갑니다.

- 외형 **255 × 324 × 170 mm**. 내부 수납을 위해 기존 108 mm에서 높이를 62 mm 늘렸습니다.
- 덮개 힌지 중심면 Z=163 mm, 상면 Z=166.4 mm. 중앙 맞댐 간격은 공칭 0.6 mm입니다.
- 중앙 유효 개구는 X=24~237.5, Y=11.5~312.5 mm, 즉 약 **213.5 × 301 mm**입니다.
- 조별 가이드 이동량 110 mm, 슬랫 피치 6 mm, 구동 휠 12톱니. 완전 열림에서도 3개 롤러가 곡선 구동 구간에 남습니다.
- 기존 리프트는 **27 mm 상승**을 유지합니다. 적재판 상면은 하강 Z=81 / 상승 Z=108 mm입니다. 높아진 케이스의 윗면까지 올라오지는 않으며, 상승 시 상자 윗면보다 62 mm 낮습니다.
- 덮개용 추가 모터 2개 + 기존 리프트 모터 1개. 기존 수동 도어·래치·잠금 솔레노이드는 이 새 기구에서 제거했습니다. 별도의 잠금 성능은 제공/검증하지 않습니다.

## 출력 발주 목록

| ID | 부품 | 수량 | 파일 X × Y × Z (mm) | 파일 |
|---|---|---:|---|---|
{table}

P06 21개 + P07 1개 + 핀 23개 + P08 롤러 46개 + P09 1개로 덮개 한 조를 구성합니다. P10은 고정 보호 덮개이며 움직이는 덮개 조각에 연결하지 않습니다. 좌우는 동일 출력 부품을 반대 방향으로 조립합니다.

STL은 개별 부품의 출력 시작 방향으로 회전하고 바닥 Z=0에 배치했습니다. 조립 위치는 `reference/r3_lift_dual_internal_slide.blend`를 확인하세요. STL 단위 정보는 없으므로 가져온 뒤 위 치수와 대조해야 합니다. 회로·배선·모터·금속 핀·금속 리프트는 출력 STL에 들어 있지 않습니다.

## 업체 공정 및 맞춤 확인

작은 힌지와 구동 부품(P06~P09)은 **PA12 SLS 또는 MJF 시제품**을 공정 후보로 제안합니다. 케이스는 324 mm 길이를 수용하는 장비가 필요하며, 업체가 큰 부품의 휨과 내부 가이드 정밀도를 확보할 공정을 제안해 주세요. 일반 취성 광경화 레진으로 가동 힌지의 수명을 보증하지 않습니다. 재료·공정 선정과 실제 하중·내구 성능 검증은 별개입니다.

출력은 모두 분리 부품으로 진행합니다. 연결 상태 그대로 일체 출력하지 않습니다. 앞뒤 가이드 판을 떼어낸 상태에서 홈을 청소할 수 있습니다. 힌지 구멍과 301 mm 긴 조각의 휨은 후가공·실물 맞춤 확인이 필요합니다. 최소 특징 치수만으로 실제 조립 가능성을 보증하지 않습니다. [Formlabs 제조사 SLS 조립/구멍 지침](https://formlabs.com/support/Design-specifications-for-3D-models-Fuse-1/)

| 맞춤 위치 | 공칭 치수 / 여유 |
|---|---|
| 금속 힌지 핀 / 구멍 | Ø1.2 / Ø1.5 mm, 지름 차 0.3 mm |
| 힌지 외경 / 이웃 슬랫 회피면 | Ø3.8 / Ø4.3 mm, 반경 여유 0.25 mm |
| 번갈아 끼우는 힌지 통 사이 | 축 방향 0.6 mm |
| 롤러 외경 / 안내 홈 폭 | Ø3.4 / 4.2 mm, 한쪽 0.4 mm |
| 힌지 핀 / 가이드 판 슬롯 | Ø1.2 / 폭 2.0 mm |
| D형 모터 축 / 휠 구멍 | Ø3.0 / Ø3.1 mm, 평면 위치 1.0 / 1.03 mm |
| 중앙 닫힘 틈 | 0.6 mm |

우선 `FIT_TEST_ONLY/`의 짧은 슬랫 3개로 핀 삽입과 30° 이상 힌지 굽힘을 확인합니다. 이는 본 발주 145개에 포함되지 않는 시험편입니다. 이어 P06 원길이 1개로 전체 길이의 직선도·핀 통과를 확인한 후 나머지를 출력합니다. 작은 구멍의 청소/리밍과 D축 맞춤은 실물을 기준으로 진행하고, 변경한 실제 치수를 기록해 주세요.

## 구매품과 모터 장착

신규 구매품은 `PURCHASED_HARDWARE.csv`에 있습니다. 덮개 모터 기준품은 [Pololu #3046 / 1000:1 Micro Metal Gearmotor HPCB 12V](https://www.pololu.com/product/3046/specs)입니다. 제조사 [Rev 6.2 치수 자료](https://www.pololu.com/file/0J1487/pololu-micro-metal-gearmotors.pdf)의 12 × 10 mm 단면, 최대 29.1 mm 몸체, Ø3 D축과 전면 9 mm 간격 M1.6 홀을 반영했습니다. 구매품 모델은 장착 공간을 확인하는 단순 외형이며 내부 기어나 권선은 모델링하지 않았습니다.

모터는 P04의 안쪽 면에 밀착하고 앞쪽에서 M1.6 나사 2개씩 체결합니다. 머리는 앞쪽 홈 안에 들어가야 하며 구동 휠에 닿으면 안 됩니다. 낮은 머리 M1.6×4를 기준으로 한 나사 물림은 약 2.2 mm입니다. 실제 모터의 허용 체결 깊이와 납품 나사 머리 치수를 대조하고 필요하면 길이/와셔를 조절하세요. D축에는 P09를 끼우고 P10을 닫아 축 방향 이탈을 막습니다. 억지 압입으로 기어박스를 누르지 않습니다.

공칭 모터 사양은 구동 여유의 실측 결과가 아닙니다. 시제품에서 좌우 마찰·필요 전류·걸림·부하를 측정해 구동 속도와 정지 조건을 정합니다. 스톨 토크를 연속 사용 토크로 간주하지 않습니다.

## 조립 순서

1. P01 가이드 홈, P04/P05 슬롯, P06/P07 힌지 구멍을 청소하고 시험편을 확인합니다.
2. 기존 R3-LIFT 하부 금속 기구·리프트 모터·적재판을 이식합니다. 원본 베이스 장착 좌표와 리프트 운동은 유지했습니다. 금속 기구를 출력 플라스틱으로 대체하지 않습니다.
3. P07을 중앙 선단에 놓고 뒤로 P06 21개를 이어 한 조를 만듭니다. 각 힌지에 Ø1.2 × 316 mm 핀, 앞뒤에 P08 롤러를 끼웁니다. 롤러 위치는 앞 Y=2.25~5.75, 뒤 Y=315.25~318.75 mm입니다. 핀은 Y=2.5~318.5 mm에 놓습니다.
4. 좌우 덮개를 각 포켓에 놓고 앞뒤 롤러를 홈에 맞춥니다. 핀의 끝은 외벽/구동 휠 보호 덮개와 가이드 판 안에서 포획됩니다. 가이드 판을 닫기 전에는 핀이 빠지지 않도록 임시 지그로 받칩니다.
5. 모터를 장착한 P04와 P05를 체결합니다. 슬롯 사이로 지나가는 핀은 움직일 수 있어야 하고 롤러는 가이드 밖으로 빠지면 안 됩니다. 구동 휠을 축에 끼우기 전 덮개의 전 구간을 손으로 확인합니다.
6. P09 휠의 홈을 앞쪽 롤러와 맞춘 후 D축에 체결합니다. 좌우 모터 축의 시작 각도는 각 휠과 맞춰 따로 잡습니다. P10 각 4개 나사로 닫고 축 방향 흔들림·마찰을 확인합니다.
7. P03 보호판, P02 정비 패널을 기존 R3 체결 방식으로 마무리합니다. 이 두 부품의 고정 나사는 기존 R3 M3 규격을 따릅니다.

## 자동 동작의 범위

모터·D축·구동 휠·롤러·덮개 연결 구조와 운동 모델을 포함했습니다. **자동 왕복을 실행할 회로, 센서 장착 상세, 배선, 제어 펌웨어는 이 출력 패키지에 포함하지 않았습니다.** 종전 1개 리프트 모터용 코드를 그대로 쓰면 두 덮개가 자동 제어되지 않습니다.

제어 순서는 양쪽 덮개 열림 확인 → 리프트 상승 → 리프트 하강 확인 → 양쪽 덮개 닫힘입니다. 좌우는 각각 끝 위치를 감지해야 하며, 어느 쪽이든 걸리거나 위치 확인이 안 되면 동작을 중단해야 합니다. 시간을 재서 모터를 계속 밀어 닫는 방식은 피하고, 위치 감지와 전류 제한/정지를 실제 기구에 맞춰 구현해야 합니다. 위치 센서의 종류·브래킷은 제어 부품 선정 시 별도 설계 대상입니다. 애니메이션의 20초 주기는 순서 설명용이며 실제 모터 속도나 펌웨어 동작 시간이 아닙니다.

## 검증과 파일

- STL 10종: 닫힌 단일 고체, 면 방향, 양의 체적, 치수, Z=0, SHA-256 확인.
- 애니메이션 **240 프레임**: 힌지 간격, 내부 수납, 구동 구간의 롤러 유지, 리프트 순서 확인.
- **{len(validation['solid_collision_frames_checked'])}개 위치**: 새 덮개/핀/롤러/휠과 케이스·가이드·기존 기구 사이 고체 겹침 검사. 0.01 mm³ 초과 간섭 없음.
- 원본 Blender 해시 보존 및 기존 리프트 20개 변환값 대조 통과.
- 공칭 강체 CAD 검증입니다. 실제 출력·전동 구동·변형·마찰·마모·나사 돌출·공차 누적·내구·테미 탑재는 미검증입니다.

`printed_parts_only.blend`는 출력 부품만 있는 조립 위치 참조입니다. `reference/r3_lift_dual_internal_slide.blend`에는 구입/금속 부품과 1~240 프레임 동작이 함께 있습니다. 두 파일 모두 조립 장면 전체를 통째로 출력하지 않습니다.

[내부 수납 동작 GIF](preview/05_internal_motion.gif) · [닫힘](preview/01_closed.png) · [열림](preview/02_open_lift_up.png) · [내부 절개](preview/04_cutaway_stored.png) · [검증 데이터](validation/geometry.json)
'''
(OUT / 'README_업체전달서.md').write_text(readme, encoding='utf-8')

html_rows = ''.join('<tr>'+''.join('<td>'+html.escape(str(v))+'</td>' for v in [r['id'], r['name_ko'], r['quantity'], ' × '.join(f'{n:g}' for n in r['dimensions_mm'])])+f'<td><a href="STL_print/{r["file"]}">STL 열기</a></td></tr>' for r in rows)
page = f'''<!doctype html><html lang="ko"><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>R3 LIFT 내부 수납형 덮개 · STL 전달서</title>
<style>body{{margin:0;background:#eef3f4;color:#173a46;font:16px/1.65 "Malgun Gothic",sans-serif}}main{{max-width:1120px;margin:auto;padding:38px 24px}}h1{{font-size:34px;line-height:1.3}}h2{{margin-top:34px}}a{{color:#126b84}}.tag{{color:#54707b}}.card{{background:white;padding:25px;border-radius:14px;margin:22px 0}}img{{max-width:100%;border-radius:10px}}table{{width:100%;border-collapse:collapse}}td,th{{padding:11px 9px;border-bottom:1px solid #dbe6e9;text-align:left}}.wide{{overflow-x:auto}}details{{margin:25px 0}}pre{{white-space:pre-wrap;font:14px/1.7 "Malgun Gothic",sans-serif}}.meta{{display:flex;gap:12px;flex-wrap:wrap}}.meta span{{background:#dbeaf0;padding:9px 16px;border-radius:7px}}footer{{color:#53717e;font-size:14px}}</style>
<main><p class="tag">업체 위탁 출력 · 기구 시제품</p><h1>R3 LIFT<br>좌우로 열리고, 상자 안으로 수납되는 덮개</h1>
<div class="meta"><span>255 × 324 × 170 mm</span><span>덮개 2조</span><span>추가 모터 2개</span><span>STL 10종 · 145개</span></div>
<div class="card"><img src="preview/00_overview.png" alt="실제 CAD 조립 및 내부 절개 미리보기"><p>두 덮개가 중앙에서 좌우로 이동한 뒤 분절 힌지로 굽어 양쪽 벽 안으로 내려갑니다. 내부 수납을 위해 높이는 기존 108 mm에서 170 mm로 늘렸습니다.</p><p>기존 리프트는 27 mm 상승을 유지하며, 상승한 적재판은 새 케이스 윗면보다 62 mm 낮습니다.</p></div>
<h2>내부 수납 동작</h2><div class="card"><img src="preview/05_internal_motion.gif" alt="양쪽 덮개가 내부로 수납되는 CAD 동작"><p>전면 일부를 잘라 내부를 보여주는 설명용 화면입니다. 모터와 금속 기구는 구매/가공품입니다.</p></div>
<h2>출력 목록</h2><p>단위 mm · 100% 배율 · 개별 STL 파일로 출력 · 수량은 아래 표 기준</p><div class="card wide"><table><thead><tr><th>ID</th><th>부품</th><th>수량</th><th>STL 크기 mm</th><th>파일</th></tr></thead><tbody>{html_rows}</tbody></table></div>
<p><a href="PRINT_LIST.csv">출력 수량 CSV</a> · <a href="PURCHASED_HARDWARE.csv">구매품 CSV</a> · <a href="README_업체전달서.md">상세 전달서</a> · <a href="reference/r3_lift_dual_internal_slide.blend">모터 포함 동작 Blender</a> · <a href="printed_parts_only.blend">출력 부품만 Blender</a></p>
<div class="card"><strong>발주 전 맞춤 시험</strong><p>FIT_TEST_ONLY의 짧은 힌지 3개로 연결과 굽힘을 확인하고, 원길이 슬랫 1개로 휨과 핀 통과를 확인한 후 전체 수량을 출력하세요. 시험편은 본 발주 145개에 포함되지 않습니다. 작은 가동 부품은 PA12 SLS/MJF를 공정 후보로 제안합니다.</p><p><a href="FIT_TEST_ONLY/T01_short_hinge_slat.stl">힌지 시험편 STL</a> · <a href="FIT_TEST_ONLY/READ_FIRST.txt">시험편 안내</a></p></div>
<div class="card"><strong>포함 범위와 확인 상태</strong><p>출력 형상, 모터 장착부, D축 구동 휠, 롤러와 슬라이드 연결 구조를 만들었습니다. STL 닫힘 검사, 240 프레임 운동 검사와 {len(validation['solid_collision_frames_checked'])}개 위치의 공칭 고체 간섭 검사를 통과했습니다.</p><p>자동 동작에는 별도 모터 드라이버·위치 감지·걸림 정지와 펌웨어가 필요합니다. 회로·센서 장착 상세·배선은 이 파일에 포함되지 않습니다. 실제 출력과 전동 구동 시험 전인 시제품 설계입니다.</p></div>
<details><summary>상세 제작·조립 전달서 전체 보기</summary><pre>{html.escape(readme)}</pre></details>
<footer>R3-LIFT 원본 보존 · <a href="validation/geometry.json">CAD 검증 기록</a> · <a href="https://www.pololu.com/product/3046/specs">모터 제조사 사양</a> · <a href="https://formlabs.com/support/Design-specifications-for-3D-models-Fuse-1/">SLS 설계 지침</a></footer></main></html>'''
(OUT / '업체전달서.html').write_text(page, encoding='utf-8')

(ROOT / 'README.md').write_text('# R3 LIFT — 양쪽 내부 수납형 전동 덮개\n\n[업체 전달용 STL ZIP](r3_lift_dual_slide_STL.zip) · [미리보기·전달서](print_ready/업체전달서.html) · [출력 STL 10종](print_ready/STL_print/)\n\n255 × 324 × 170 mm. 두 덮개가 좌우로 이동한 뒤 힌지 슬랫으로 굽어 양쪽 벽 안에 수납됩니다. 덮개용 12 V 감속모터 2개와 D축 구동 휠을 반영했고 기존 27 mm 리프트를 유지했습니다.\n\n회로·배선·금속품은 출력 STL에서 제외했습니다. 자동 제어 회로·센서 장착 상세·펌웨어 및 실물 시험은 별도입니다. 높이를 늘려 상승한 적재판은 새 윗면보다 62 mm 낮습니다.\n\n![조립과 내부 수납](print_ready/preview/00_overview.png)\n\n[전체 제작 설명과 수량](print_ready/README_업체전달서.md) · [구매품](print_ready/PURCHASED_HARDWARE.csv) · [동작 Blender](r3_lift_dual_internal_slide.blend) · [검증](validation/geometry.json)\n', encoding='utf-8')

inventory = []
for path in sorted(OUT.rglob('*')):
    if path.is_file() and path.name != 'DELIVERY_FILES_SHA256.json':
        inventory.append({'file': path.relative_to(OUT).as_posix(), 'bytes': path.stat().st_size,
                          'sha256': hashlib.sha256(path.read_bytes()).hexdigest()})
(OUT / 'DELIVERY_FILES_SHA256.json').write_text(json.dumps(inventory, ensure_ascii=False, indent=2)+'\n', encoding='utf-8')
archive_path = ROOT / 'r3_lift_dual_slide_STL.zip'
with zipfile.ZipFile(archive_path, 'w', zipfile.ZIP_DEFLATED, compresslevel=6) as archive:
    for path in sorted(OUT.rglob('*')):
        if path.is_file():
            archive.write(path, 'r3_lift_dual_slide_STL/'+path.relative_to(OUT).as_posix())
with zipfile.ZipFile(archive_path) as archive:
    assert archive.testzip() is None
    for entry in inventory:
        assert hashlib.sha256(archive.read('r3_lift_dual_slide_STL/'+entry['file'])).hexdigest() == entry['sha256']
    production = [n for n in archive.namelist() if '/STL_print/' in n and n.endswith('.stl')]
    assert len(production) == 10
print(json.dumps({'package': str(archive_path), 'bytes': archive_path.stat().st_size,
                  'production_stl_types': len(production), 'printed_pieces': sum(r['quantity'] for r in rows),
                  'extra_fit_test_stl': 1, 'sha256_files_verified': len(inventory), 'zip_crc_pass': True}, ensure_ascii=False, indent=2))
