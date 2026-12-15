"""Package the checked long-axis mechanism, with no pressure sensing."""
import csv,hashlib,html,json,shutil,zipfile
from pathlib import Path
import manifold3d as md,numpy as np,trimesh
ROOT=Path(__file__).resolve().parent
OUT=ROOT/'print_ready'
ZIP_NAME='r3_long_axis_floor_return_H121_STL'
m=json.loads((OUT/'print_manifest.json').read_text(encoding='utf-8'))
v=json.loads((ROOT/'validation/geometry.json').read_text(encoding='utf-8'))
e=json.loads((ROOT/'validation/engineering.json').read_text(encoding='utf-8'))
assert v['pass'] and len(v['solid_collision_frames_checked'])==240
assert m['outside_mm']==[255,324,121] and not m['weighing_retained'] and m['actuator_count']==4
rows=m['parts'];quantity=sum(r['quantity'] for r in rows)
assert len(rows)==14 and quantity==174
for folder in ('reference','validation','source','FIT_TEST_ONLY'):(OUT/folder).mkdir(exist_ok=True)
shutil.copy2(ROOT/'r3_long_axis_floor_return.blend',OUT/'reference/r3_long_axis_floor_return.blend')
for filename in ('geometry.json','engineering.json'):shutil.copy2(ROOT/'validation'/filename,OUT/'validation'/filename)
for filename in ('build_long.py','kinematics.py','profile_drive.py','right_angle_drive.py','direct_lift.py','validate_long.py','engineering_report.py','render_single.py','package_long.py','verify_delivery.py'):
    shutil.copy2(ROOT/filename,OUT/'source'/filename)
(OUT/'source/REBUILD_NOTE.txt').write_text('Units: mm. Blender4.5.3, numpy1.26.4, trimesh4.7.4, manifold3d3.2.1, networkx3.5, Pillow11.3.\nBuild sequence: build_long.py -> validate_long.py -> engineering_report.py -> render_single.py -> package_long.py -> verify_delivery.py. Run Python scripts with Blender --background --python-exit-code 1 --python.\nBuild and validation inspect the original sibling R3-LIFT .blend only for provenance hashing; no original pressure or tray mesh is retained. Original workspace layout is required for this hash check. Delivered STL and Blender files open independently.\nSource SHA256: '+m['source_sha256']+'\n',encoding='utf-8')

# Four knuckle pitches cut from the actual production slat, for fit checking.
r=next(r for r in rows if r['id']=='P06')
mesh=trimesh.load_mesh(OUT/'STL_print'/r['file'],process=True)
solid=md.Manifold(md.Mesh(np.asarray(mesh.vertices,np.float32),np.asarray(mesh.faces,np.uint32)))
axis=int(mesh.extents.argmax());size=mesh.extents+2;origin=np.full(3,-1.)
size[axis]=235/18*4;origin[axis]=0
data=(solid^md.Manifold.cube(size).translate(origin)).to_mesh()
coupon=trimesh.Trimesh(np.asarray(data.vert_properties)[:,:3],np.asarray(data.tri_verts),process=True)
coupon.merge_vertices(digits_vertex=5);coupon.update_faces(coupon.nondegenerate_faces());coupon.remove_unreferenced_vertices()
coupon.apply_translation(-coupon.bounds[0])
assert coupon.is_watertight and len(coupon.split())==1 and coupon.volume>0
coupon.export(OUT/'FIT_TEST_ONLY/T01_short_hinge_slat.stl')
(OUT/'FIT_TEST_ONLY/READ_FIRST.txt').write_text('선행 맞춤 시험편은 본 발주174개에 포함되지 않습니다.\nT01 3개와 Ø1.2 x약60mm 핀4개로 핀 삽입과 굽힘을 확인하세요.\nP06 원길이235mm 슬랫1개, P08 롤러8개, P09 휠1개로 휨과 맞춤을 확인한 뒤 본 수량을 출력하세요.\n상단과 하단 두 곡선, 바닥 이행부 전체의 수동 이송도 확인하세요.\n',encoding='utf-8')

motor_url=e['sources']['motor'];bearing_url=e['sources']['bearing']
hardware=[
 ['H01','덮개 감속모터',2,'Pololu #3046, 1000:1 HPCB 12V, Ø3 D축','https://www.pololu.com/product/3046/specs','한쪽 위·아래 배치. 두 축의 위상 동기 제어 필요.'],
 ['H02','황동 직각 마이터 기어',4,'SDP/SI A 1B 4MY06020, m0.6, 20T, Ø4 H8','https://shop.sdp-si.com/a-1b-4my06020.html','장착거리10, 길이6.4, 허브Ø7. 출력2탭/입력1탭 M2 방사 후가공.'],
 ['H03','출력축 부싱',2,'igus GSM-0405-04, 4x5.5x4mm','https://www.igus.com/ContentData/Products/Downloads/iglide_G300_FM_USen.pdf','출력 좌석 끼워맞춤 후가공.'],
 ['H04','덮개 힌지 핀',52,'스테인리스 정밀 원봉 Ø1.2 x251mm','','롤러104개와 조립. 버 제거·직선도 확인.'],
 ['H05','덮개 출력축 가공',2,'강재 Ø4 x18mm, D면 깊이0.4mm','','전체 Blender/right_angle_drive.py 기준.'],
 ['H06','입력축 변환 슬리브',2,'황동 외경3.98/내경3.02 x4.5mm','','허브 뒤1.5mm에 Ø2.1 방사 여유홀. 슬리브 자체 탭 금지.'],
 ['H07','직접 승강 모터·나사·너트',2,'8E11S0504SC5-100RS, 20x20x28.2mm, 0.5A/상, Tr3.5x1',motor_url,'모터 전면부터 나사67.3mm 주문가공. 기본100mm 축은 간섭.'],
 ['H08','긴 직선 베어링',4,'THK LM6LUU, 6x12x35mm',bearing_url,'F01 분할 클램프에 삽입. 끼워맞춤은 입고품 기준.'],
 ['H09','수직 가이드 축',4,'연마·열처리 강재 Ø6 x96mm','','F06과 같은 부품. 중복 발주 제외.'],
 ['H10','적재판 고정 스탠드오프',4,'알루미늄 Ø6 x28mm, 양단 M3 깊이8mm 막힌 탭','','F02 가공 참고와 동일. 중복 발주 제외.'],
 ['H11','승강 모터 전면 나사',8,'M2x5, 머리 Ø3.8 x높이1.5mm 이하','','15.4mm 사각 피치, 물림2mm; 모터 탭 깊이2.4mm 최대.'],
 ['H12','승강 너트 고정 나사',6,'M3x6, 머리 Ø5.5 x높이3mm 이하','','F01의 Ø2.5 예비홀 M3 탭. PCD12.7, 120도3개.'],
 ['H13','승강 모터 바닥 나사',4,'M3x6','','P11 발을 케이스에 고정.'],
 ['H14','가이드 하부 소켓 나사',8,'M2x5, 머리 Ø3.8 x높이1.4mm 이하','','4mm 높이 P12 카운터보어에 머리 수납.'],
 ['H15','앞 가이드 상부 나사',4,'M2x16, 머리 Ø3.8 x높이1.4mm 이하','','P13 카운터보어.'],
 ['H16','뒤 가이드 상부 나사',4,'M2 유효길이24mm, 낮은 머리','','필요 시 M2x25를24mm로 마감.'],
 ['H17','가이드 축 무두나사',6,'M2x3 평끝','','하부4 + 앞 상부2. 레일을 닫기 전 체결.'],
 ['H18','뒤 상부 축 무두나사',2,'M2x8 평끝','','뒤 레일을 닫기 전 체결.'],
 ['H19','베어링 클램프 체결',4,'M2.5x18 볼트 + M2.5 너트 각4개','','분할 폭0.8mm. 베어링 외피 변형 주의.'],
 ['H20','앞 복귀 레일 나사',11,'M2x6, 머리 Ø3.6 x높이1.4mm 이하','','P04, 이번 긴 방향 레일 좌표 사용.'],
 ['H21','뒤 복귀 레일 나사',11,'M2x5 접시머리, 머리 Ø4.4mm 이하','','P05 내부 면과 평면 유지.'],
 ['H22','바닥 통로 패널 나사',6,'M2x6 접시머리, 머리 Ø4.4mm 이하','','P03 아래에서 체결, 바닥면에 수납.'],
 ['H23','덮개 구동 휠 보호판 나사',8,'M2x5 낮은 머리','','P10 볼트 원 반경14mm.'],
 ['H24','덮개 모터 전면 나사',4,'M1.6x3, 머리 Ø3.2 x높이1.1mm 이하','','입고 모터의 물림·깊이 확인.'],
 ['H25','출력 기어 무두나사',4,'M2x6','','출력 황동 허브 탭2개씩과 P09 여유홀 정렬.'],
 ['H26','입력 기어 무두나사',2,'M2x3','','황동 허브에서 슬리브 여유홀을 지나 모터 D면 체결.'],
 ['H27','스탠드오프 아래 나사',4,'M3x8 소켓, 머리 Ø5.5 x높이3mm 이하','','F01 아래에서 위로 체결.'],
 ['H28','적재판 위 나사',4,'M3x8 접시머리, 머리 Ø6 x높이1.5mm 이하','','판 상면과 평면 유지. 모델의 접시머리 치수와 입고품 대조.'],
 ['H29','정비 패널 나사',2,'M3x6 낮은 머리','','P02 앞에서 체결.'],
]
with (OUT/'PURCHASED_HARDWARE.csv').open('w',newline='',encoding='utf-8-sig') as f:
    writer=csv.writer(f);writer.writerow(['ID','품명','수량','규격','제조사자료','조립·가공 메모']);writer.writerows(hardware)
with (OUT/'FABRICATION_LIST.csv').open('w',newline='',encoding='utf-8-sig') as f:
    writer=csv.writer(f);writer.writerow(['부품','수량','재료','X_mm','Y_mm','Z_mm','참고_STL','주의'])
    for r in m['lift']['fabrication']:writer.writerow([r['object'],1,r['material'],*r['dimensions_mm'],'reference/fabrication/'+r['file'],'플라스틱 출력 제외. 탭·공차·끼워맞춤 후가공 필요.'])
part_table='\n'.join('| '+' | '.join([r['id'],r['name_ko'],str(r['quantity']),' × '.join(f'{n:g}' for n in r['dimensions_mm']),f"[STL](STL_print/{r['file']})"])+' |' for r in rows)
clear_volume=282.5*208.5*41.1/1e6
readme=f'''# R3 긴 방향 개폐·바닥 수납 H121 — 업체 전달서

외형 **255 × 324 × 121 mm**, 모터 총 **4개**: 높이 조절용2개 + 분절 덮개용2개. 물품1.2kg은 설계 검토 조건입니다. 압력·무게 센서, 계량용 지지대, 과부하 지주, 별도 측면 스커트와 전동 잠금장치를 제거했습니다.

덮개는 **324mm 긴 방향**으로 이동합니다. 한 장의 핀 연결 슬랫이 한쪽 위 휠에서 벽으로 내려가고, 아래 휠을 거쳐 바닥 전용 통로에 수납됩니다. 분절 덮개가 굽어 들어가는 원리는 유지했습니다.

본 발주 **STL14종 / 총174개 / 1세트**, mm, 배율100%. 모터·회로·금속 프레임·적재판은 출력 수량에서 제외합니다. 금속 가공 참고 형상은 `reference/fabrication/`에 있습니다.

![CAD 미리보기](preview/00_overview.png)

## 치수와 구성

| 항목 | 설계값 |
|---|---|
| 외형 | 255 ×324 ×121mm, 직전 단방향 H129보다8mm / H140보다19mm 낮음 |
| 작동 바닥 | 1층 장비 바닥 + 2층 가동 적재판 |
| 덮개 수납부 | 장비 바닥 밑9mm 통로, 탈착 바닥판 P03 |
| 실제 최하단부터 적재판 상면 | 하강71 → 상승121mm |
| 직접 승강량 | 50mm, 상승 시 상자 윗면과 일치 |
| 적재판 외곽 | 228 ×282.5 ×3mm, 뒤 가이드 회피부와 나사축 구멍 포함 |
| 막힘 없는 적재 사각형 | 208.5 ×282.5mm |
| 닫힌 공칭 적재 높이 | 41.1mm, 힌지 최하단 기준, 공차·휨 차감 전 |
| 사각 공간 공칭 용적 | 약{clear_volume:.2f}L |
| 덮개 부품 | 일반 슬랫50 + 선단1, 핀52, 롤러104 |
| 슬랫 길이 / 핀 | 235mm / Ø1.2 ×251mm |
| 덮개 가이드 이동량 | 291mm, 월드 Y 방향 |
| 구동 휠 | 한쪽 위·아래 각1개, 피치6mm /12톱니 |
| 승강 모터 | 20 ×20 ×28.2mm 2개, 모터 면부터 나사 길이67.3mm |
| 가이드 | Ø6 ×96mm 4개 + 6 ×12 ×35mm 긴 베어링4개 |
| 1층 부품 예약 공간 | 116 ×150 ×20mm, 월드 X69~185/Y90~240/Z6~26 |

121mm는 이번 배치의 설계 높이입니다. 기존 H140의 적재 높이18.1mm에서41.1mm로 늘었습니다. 바로 전 H129와 비교하면 외형을8mm 낮추면서 닫힌 적재 높이는45.1mm에서41.1mm로4mm 줄었습니다. 원래 A4 전장을 수용하는 설계로 취급하면 안 됩니다. 위 적재 사각형 치수를 확인하세요.

무게 센서를 제거해 적재판은 네 개의 단단한 스탠드오프로 프레임에 직접 고정됩니다. 가이드 축과 베어링은 승강에 필요한 수동 지지 부품입니다. 고정 중간 데크는 없습니다. P03은 덮개 통로의 탈착 바닥판입니다.

반대편에는 기존 요청대로 **수동 잠금장치용 보강면과 M3 예비홀4개만** 남겼습니다. 실제 잠금장치·걸쇠·잠금 모터는 포함하지 않았습니다. 추가 액추에이터는 없습니다. 끝 위치 스위치는 선택 답변이 없어 이번 기구·구매 목록에 추가하지 않았습니다. 회로와 자동 정지 제어는 제작 범위에서 별도입니다.

## 좌표와 조립 방향

Blender 월드 좌표는 X=255mm, Y=324mm 긴 방향, Z=높이입니다. 장비 바닥 밑면이 Z0, 실제 최하단은 Z−9, 상자 윗면은 Z112입니다.

소스와 금속 가공 JSON의 좌표는 조립 로컬 좌표입니다. **월드 X=255−로컬 Y / 월드 Y=로컬 X / Z 동일**입니다. 개별 출력 STL은 조립 좌표가 아닌 바닥 Z0 출력 방향으로 회전해 둔 파일입니다. `print_to_local_mm`에 변환을 기록했습니다.

승강 축 월드 위치는 (X239,Y100)와 (X18,Y230)입니다. 덮개 위·아래 휠의 회전축은 월드 Y24, 높이 Z{112-7-6/(2*np.sin(np.pi/12)):.5f}와 Z{-3+6/(2*np.sin(np.pi/12)):.5f}입니다. 긴 옆면에서 두 휠이 한쪽 상단·하단으로 모인 것을 확인할 수 있습니다.

## 플라스틱 출력

| ID | 부품 | 수량 | 출력 방향 크기mm | 파일 |
|---|---|---:|---|---|
{part_table}

조립 장면 전체를 통째로 출력하지 말고 위14종 수량을 사용하세요. 케이스의324mm 길이를 수용하는 위탁 장비를 기준으로 했습니다. PA12 SLS를 우선 공정 후보로 업체와 맞추고, 작은 구멍과 긴 얇은 부품의 휨을 공정 시험으로 확인하세요. [EOS PA12 자료](https://www.eos.info/polymer-solutions/polymer-materials/multipurpose)는 힌지와 나사 구조를 가진 기능 시제품을 용도로 제시합니다. 이를 바탕으로 선정한 공정 후보이며 이번 부품의 강도·공차는 실물 검증 전입니다.

공칭 여유: 힌지 핀Ø1.2/구멍Ø1.5, 롤러Ø3.4/홈 폭4.2, 레일 핀 슬롯 폭2.0, 힌지 축방향 여유0.6, 굽힘 반경 여유0.25mm. 레일과 본체 결합면은0.15mm 여유입니다. P10은 지름31.4mm, 볼트 원 반경14mm입니다. 이전 짧은 방향 슬랫·레일과 혼용하지 마세요.

먼저 `FIT_TEST_ONLY/`의 짧은 슬랫3개로 핀 삽입과 굽힘을 확인하세요. 이어235mm 원길이 슬랫1개, 롤러와 휠을 출력해 맞춤을 확인하고 본 수량을 출력합니다. 시험편 수량은174개에 포함하지 않습니다.

## 금속 가공과 구매품

[가공표](FABRICATION_LIST.csv), [가공 형상·로컬 좌표](reference/fabrication/FABRICATION.json), [구매품 CSV](PURCHASED_HARDWARE.csv)를 함께 전달하세요.

- F01 알루미늄 개방형 프레임: 가로대·리브·분할 베어링 클램프를 갖습니다. 너트 플랜지는3mm 받침 위에 놓습니다. Ø2.5 예비홀을 M3 탭으로 마감합니다.
- C_CARGO_TRAY: 알루미늄3mm 판. 네 개의 Ø3.3 관통홀과 접시머리 자리, 뒤쪽 회피부를 사용합니다. 볼트 머리가 판 위로 나오면 안 됩니다.
- F02_TRAY_STANDOFF: 알루미늄Ø6 ×28mm 4개, 양단 M3 막힌 탭 깊이8mm. 아래 M3x8 소켓 볼트4개와 위 M3x8 접시머리4개로 고정합니다. 참고 STL의Ø2.5 구멍은 탭 전 예비홀입니다.
- F06: 연마·열처리 가이드 축Ø6 ×96mm 4개. 구매 H09와 동일하므로 중복 발주하지 않습니다.
- 덮개 출력축Ø4 ×18mm와 황동 변환 슬리브는 전체 조립 모델 기준으로 가공합니다. 구매 마이터 기어 허브에는 M2 방사 탭을 추가합니다.

가공 참고 STL은 완성 공차 도면을 대신하지 않습니다. 모터 탭 깊이, 나사 머리 치수, 베어링 끼워맞춤은 실제 입고품과 대조합니다. 센서 스페이서·M6 계량 볼트·과부하 스토퍼는 발주하지 않습니다.

## 구동 조건

덮개 모터2개는 [Pololu #3046](https://www.pololu.com/product/3046/specs), 직각 전달은 [SDP/SI A 1B 4MY06020](https://shop.sdp-si.com/a-1b-4my06020.html) 기어4개입니다. [모터 치수도](https://www.pololu.com/file/0J1487/pololu-micro-metal-gearmotors.pdf), [기어 치수도](https://shop.sdp-si.com/media/pdf/80501152.pdf). 구매 기어는 회전 외형을 모델링했으며 실제 치형은 구매품에 의존합니다.

덮개가 닫혀 있을 때 꼬리는 아래 휠까지 닿지 않습니다. 아래 휠은 꼬리가 도착할 때 위상이 맞아야 하고 이후 위·아래 휠이 같은 이송량으로 움직여야 합니다. 같은 전압만으로 두 DC 모터의 동기화를 보장할 수 없습니다. CAD 애니메이션은 경로와 조립 위상을 보여줍니다. 위치·회전 검출을 포함한 제어 방법은 실제 구동 제작 전에 확정해야 하며, 추가 센서와 제어 부품은 이번 승인 범위에 넣지 않았습니다.

승강은 [8E11S0504SC5-100RS]({motor_url}) 두 개, 0.5A/상, 리드1mm입니다. 나사는 **모터 면부터67.3mm로 제조사 주문가공**해야 합니다. 기본100mm 나사 제품은 상단에 간섭합니다. [제조사 치수도](https://www.stepperonline.ca/image/catalog/dimensions/8E11S0504SC5-100RS_Dimension.svg).

추력 검토의 초기 속도는1mm/s로50mm 상승에 약50초입니다. 영상 재생시간은 실제 속도가 아닙니다. 제조사 곡선24V 드라이버/0.5A 조건에서 약39N에0.65를 적용한 축당 검토값은25.35N입니다. 이동 기구 질량은 약{e['estimated_moving_dead_mass_kg']:.2f}kg, 물품1.2kg 가장자리 적재를 포함한 계산상 최대 요구 추력은{e['worst_required_N_per_motor']:.1f}N입니다. [곡선]({e['sources']['curve']})과 [계산 가정](validation/engineering.json)을 참고하세요.

두 승강축은 원점과 높이를 맞춰 제어해야 합니다. 가이드와 프레임 정렬, 마찰, 출력물 변형은 이 계산으로 검증되지 않습니다. [THK 긴 베어링 자료]({bearing_url})를 사용했습니다. 실제1.2kg 하중·편심·마찰·동기 구동 시험으로 사용할 속도와 하중을 확정해야 합니다.

## 조립 순서

1. 출력품을 세척하고 시험편·레일 맞춤을 확인합니다. P03 바닥판과 앞뒤 레일을 열어 둡니다.
2. P11 고정대2개, P12 소켓4개와 승강 모터를 장착합니다. 아래 덮개 모터의 바닥 회피 포켓을 확인합니다.
3. F01에 베어링4개와 승강 너트2개를 장착하고 나사축·가이드에 끼웁니다. P13/P14 상부 고정대를 조립합니다. 축 무두나사는 레일을 닫기 전에 체결합니다.
4. 프레임에 스탠드오프4개와 적재판을 고정합니다. 적재판 아래 센서나 추가 계량부는 없습니다.
5. 선단 P07 하나와 P06 50개를 핀52개로 연결하고, 양 끝 롤러104개를 가이드에 넣습니다. 긴 방향을 따라 위 곡선→벽→아래 곡선→바닥으로 수동 이송을 확인합니다.
6. 두 덮개 휠·직각 기어·부싱·모터를 위상에 맞춰 조립합니다. P04/P05/P10과 P03/P02를 체결합니다. 나사 머리가 덮개나 적재판 통로에 나오지 않아야 합니다.
7. 움직임 순서는 덮개 완전 수납→적재판 상승→적재판 완전 하강→덮개 닫힘입니다. 추후 수동 잠금을 장착하면 작동 전 해제해야 합니다.

## 검사 결과와 범위

STL14종은 모두 닫힌 단일 고체, 일관된 면 방향, 양의 체적, 치수·수량·바닥 Z0·SHA256을 확인했습니다. **240개 동작 위치 전체**에서 실제 변환된 고체를 검사해0.01mm³ 초과 예상 밖 겹침이 없습니다. 덮개가 완전히 수납된 후에만 승강하고, 적재판은 상자 윗면까지 올라갑니다. 상단 휠의 최소 맞물림 롤러는{v['minimum_drive_rollers_engaged']}개이며 완전 열림 때 아래 휠에도2개 이상 남습니다. 덮개와 통로 바닥의 최소 공칭 수직 틈은 약{v['shutter_to_duct_bottom_gap_mm']:.2f}mm입니다.

직동부·레일·바닥·새 적재판 체결 나사 머리를 포함했습니다. 나사산/예비홀 접촉과 구입 마이터 기어/축 결합은 보고서에 기재된 쌍만 제외했습니다. 덮개 모터 고정 나사·기어 무두나사·P10/정비 패널 나사의 최종 실물 머리와 배선·위치 스위치·실제 잠금장치는 검사 모델에 포함하지 않았습니다. 연속 프레임 사이 동작, 출력 공차, 강도·처짐·마모·실제 전동 구동과1.2kg 하중은 시험 전입니다.

[동작 GIF](preview/05_internal_motion.gif) · [전체 조립 Blender](reference/r3_long_axis_floor_return.blend) · [출력품만 Blender](printed_parts_only.blend) · [기하 검사](validation/geometry.json)
'''
(OUT/'README_업체전달서.md').write_text(readme,encoding='utf-8')
html_rows=''.join('<tr>'+''.join('<td>'+html.escape(str(a))+'</td>' for a in (r['id'],r['name_ko'],r['quantity'],' × '.join(f'{x:g}' for x in r['dimensions_mm'])))+f'<td><a href="STL_print/{r["file"]}">STL</a></td></tr>' for r in rows)
page=f'''<!doctype html><html lang="ko"><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>R3 긴 방향 바닥 수납 H121</title>
<style>body{{margin:0;background:#edf3f4;color:#173a46;font:16px/1.75 "Malgun Gothic",sans-serif}}main{{max-width:1100px;margin:auto;padding:28px 24px}}h1{{font-size:34px;line-height:1.35}}a{{color:#17687d}}.card{{background:white;padding:24px;border-radius:12px;margin:20px 0}}img{{max-width:100%;border-radius:8px}}table{{border-collapse:collapse;width:100%}}td,th{{padding:9px;text-align:left;border-bottom:1px solid #d9e4e7}}.wide{{overflow:auto}}.meta{{display:flex;gap:10px;flex-wrap:wrap}}.meta span{{background:#d7e8ec;border-radius:6px;padding:8px 12px}}pre{{white-space:pre-wrap;font:14px/1.8 "Malgun Gothic",sans-serif}}</style>
<main><p>위탁 출력 · R3 LIFT 수정안</p><h1>긴 방향으로 열려<br>바닥 통로에 수납되는 덮개.</h1>
<div class="meta"><span>255 ×324 ×121mm</span><span>압력·계량 제거</span><span>모터4개</span><span>승강50mm</span><span>STL14종 ·174개</span></div>
<div class="card"><img src="preview/00_overview.png" alt="긴 방향 덮개와 직접 승강 CAD"><p>324mm 방향으로 이동하는 한 장의 분절 덮개. 한쪽 위·아래 휠을 거쳐 바닥으로 들어갑니다. 적재판은 상자 윗면까지 올라갑니다.</p></div>
<h2>동작</h2><div class="card"><img src="preview/05_internal_motion.gif" alt="긴 방향 덮개 수납과 적재판 승강"><p>절개는 구조 설명용이며 재생시간은 실제 속도가 아닙니다.</p></div>
<div class="card"><h2>두 작동 바닥과 더 낮은 외형</h2><p>장비용 바닥과 가동 적재판을 남겼습니다. 그 아래에는9mm 덮개 복귀 통로가 있습니다. 적재판은 실제 최하단 기준71mm에서121mm까지 상승합니다. 막힘 없는 사각 공간은208.5 ×282.5 ×41.1mm입니다.</p><img src="preview/06_open_floor_down.png" alt="덮개 수납 후 하강 적재 공간"></div>
<h2>출력 파일</h2><p>mm ·100% · 총174개. 모터·회로·금속 가공품은 출력 수량에 포함하지 않습니다.</p><div class="card wide"><table><thead><tr><th>ID</th><th>부품</th><th>수량</th><th>출력 크기mm</th><th>파일</th></tr></thead><tbody>{html_rows}</tbody></table></div>
<p><a href="PRINT_LIST.csv">출력 수량</a> · <a href="PURCHASED_HARDWARE.csv">구매품</a> · <a href="FABRICATION_LIST.csv">가공표</a> · <a href="README_업체전달서.md">상세 제작 전달서</a></p>
<div class="card"><h2>반영 범위</h2><p>승강 모터2개와 덮개 모터2개만 사용합니다. 압력·무게 측정과 계량 지지대, 전동 잠금은 제거했습니다. 반대편 수동 잠금용 체결부만 남겼으며 위치 스위치와 제어 회로는 추가하지 않았습니다.</p><p>승강 나사는 모터 면부터67.3mm 주문가공이 필요합니다. 물품1.2kg은 설계 검토 조건이며 실제 하중·구동 시험은 남아 있습니다.</p><a href="FIT_TEST_ONLY/T01_short_hinge_slat.stl">힌지 시험편</a> · <a href="FIT_TEST_ONLY/READ_FIRST.txt">시험 안내</a></div>
<div class="card"><strong>CAD 확인</strong><p>STL14종과240개 동작 위치의 기하 검사를 통과했습니다.</p><a href="validation/geometry.json">기하 검사</a> · <a href="validation/engineering.json">추력 검토</a> · <a href="reference/r3_long_axis_floor_return.blend">전체 조립 Blender</a> · <a href="printed_parts_only.blend">출력품만 Blender</a></div>
<details><summary>전체 제작·조립 전달서</summary><pre>{html.escape(readme)}</pre></details></main></html>'''
(OUT/'업체전달서.html').write_text(page,encoding='utf-8')
(ROOT/'README.md').write_text('# R3 긴 방향 개폐·바닥 수납 H121\n\n255 ×324 ×121mm. 덮개는324mm 긴 방향으로 한쪽 위·아래 휠을 거쳐 바닥 통로에 수납됩니다. 압력·무게 감지와 계량 지지대를 제거하고 승강2개·덮개2개 모터만 유지했습니다. 승강량50mm, 적재판은 윗면까지 올라옵니다.\n\n[STL ZIP]('+ZIP_NAME+'.zip) · [미리보기·업체 전달서](print_ready/업체전달서.html) · [STL14종·174개](print_ready/PRINT_LIST.csv)\n\n수동 잠금 체결부만 남겼습니다. 위치 스위치·제어 회로는 추가하지 않았습니다. 물품1.2kg은 설계 조건이며 실물 하중·구동 시험은 별도입니다. 이전 파일은 보존했습니다.\n',encoding='utf-8')
inventory=[{'file':p.relative_to(OUT).as_posix(),'sha256':hashlib.sha256(p.read_bytes()).hexdigest(),'bytes':p.stat().st_size} for p in sorted(OUT.rglob('*')) if p.is_file() and p.name!='DELIVERY_FILES_SHA256.json']
(OUT/'DELIVERY_FILES_SHA256.json').write_text(json.dumps(inventory,ensure_ascii=False,indent=2)+'\n',encoding='utf-8')
with zipfile.ZipFile(ROOT/(ZIP_NAME+'.zip'),'w',compression=zipfile.ZIP_DEFLATED,compresslevel=6) as archive:
    for path in sorted(OUT.rglob('*')):
        if path.is_file():archive.write(path,ZIP_NAME+'/'+path.relative_to(OUT).as_posix())
print('PACKAGED',ZIP_NAME,'files',len(inventory)+1,'printed',quantity,flush=True)
