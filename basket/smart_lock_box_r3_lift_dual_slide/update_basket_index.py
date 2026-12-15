from pathlib import Path

path = Path(__file__).resolve().parent.parent / 'README.md'
old = path.read_text(encoding='utf-8')
if not old.startswith('# 스마트 상자 — R3-LIFT 내부 수납형'):
    assert old.startswith('# 스마트 잠금 상자 — R3-LIFT')
    intro = '''# 스마트 상자 — R3-LIFT 내부 수납형 전동 덮개

**현재 제작 파일은 좌우 두 덮개가 상자 양옆 벽 안으로 수납되는 R3-LIFT 기반 설계입니다.** 내부 수납을 위해 외형을 255 × 324 × 170 mm로 변경했고, 덮개용 감속모터 2개와 구동 휠을 반영했습니다. 기존 리프트의 상승량은 27 mm입니다.

- **[내부 수납형 STL ZIP](smart_lock_box_r3_lift_dual_slide/r3_lift_dual_slide_STL.zip)** · [업체 전달서·동작 미리보기](smart_lock_box_r3_lift_dual_slide/print_ready/업체전달서.html)
- [설계 설명](smart_lock_box_r3_lift_dual_slide/README.md) · [출력 STL 10종·총 145개](smart_lock_box_r3_lift_dual_slide/print_ready/STL_print/) · [모터·금속 핀 구매 목록](smart_lock_box_r3_lift_dual_slide/print_ready/PURCHASED_HARDWARE.csv)
- [동작 Blender](smart_lock_box_r3_lift_dual_slide/r3_lift_dual_internal_slide.blend) · [CAD 검사 결과](smart_lock_box_r3_lift_dual_slide/validation/geometry.json)

회로·배선·구매품은 출력 STL에서 제외했습니다. 자동 구동 회로·센서 장착 상세·펌웨어와 실물 시험은 별도입니다. 높이가 늘어 상승 상태의 적재판은 새 케이스 윗면보다 62 mm 낮습니다.

![내부 수납형 전동 덮개](smart_lock_box_r3_lift_dual_slide/print_ready/preview/00_overview.png)

## 이전 R3-LIFT 자료
'''
    path.write_text(intro + old.split('\n', 1)[1], encoding='utf-8')
print('BASKET_INDEX_UPDATED')
