# 스마트 상자 — R3 LIFT 긴 방향 수납 H121

**현재 제작 파일은 255 × 324 × 121 mm의 긴 방향 개폐 설계입니다.** 덮개 한 장이 324 mm 방향으로 이동하고, 한쪽 위·아래 구동 휠을 거쳐 바닥 통로에 수납됩니다. 압력·무게 센서와 계량 지지대를 제거하고 승강 모터 2개와 덮개 모터 2개만 유지했습니다.

- **[H121 최신 STL ZIP](smart_lock_box_r3_long_return/r3_long_axis_floor_return_H121_STL.zip)** · [업체 전달서·동작 미리보기](smart_lock_box_r3_long_return/print_ready/업체전달서.html)
- [설계 설명](smart_lock_box_r3_long_return/README.md) · [출력 STL 14종·총 174개](smart_lock_box_r3_long_return/print_ready/PRINT_LIST.csv) · [구매·가공 안내](smart_lock_box_r3_long_return/print_ready/README_업체전달서.md)
- [동작 Blender](smart_lock_box_r3_long_return/r3_long_axis_floor_return.blend) · [CAD 검사 결과](smart_lock_box_r3_long_return/validation/geometry.json)

1층 장비 바닥과 2층 가동 적재판을 유지합니다. 적재판은 실제 최하단에서 71 → 121 mm, 총 50 mm 올라 상자 윗면과 일치합니다. 막힘 없는 공칭 적재 공간은 208.5 × 282.5 × 41.1 mm입니다. 아래 9 mm 통로는 덮개 수납부입니다.

잠금장치는 반대편 체결부만 남겼습니다. 위치 스위치와 제어 회로는 추가하지 않았습니다. 금속 프레임·적재판·축은 별도 가공품이며, 모터·회로는 플라스틱 출력 목록에서 제외합니다. 물품 1.2 kg은 설계 검토 조건으로 실물 하중·전동 구동 시험은 남아 있습니다.

![H121 긴 방향 수납 설계](smart_lock_box_r3_long_return/print_ready/preview/00_overview.png)

이전 파일은 보존했습니다: [H129 짧은 방향·계량 유지](smart_lock_box_r3_single_return/README.md) · [H140 좌우 덮개](smart_lock_box_r3_lift_dual_slide_h140/README.md) · [H170 보관본](smart_lock_box_r3_lift_dual_slide/README.md).

## 이전 R3-LIFT 자료

**R4를 폐기하고 R3를 기준으로 다시 설계했습니다.** 모터는 하부 회로 공간 안에 완전히 들어가며, 종이를 담는 중간 바닥이27mm 올라옵니다. 사용자가 허용한 외형은255×324×108mm입니다.

![R3-LIFT 상승 상태](smart_lock_box_r3_lift/drawings/01_raised.png)

- **[새 설계 설명](smart_lock_box_r3_lift/README.md)**
- **[R3-LIFT 위탁 출력 ZIP](smart_lock_box_r3_lift/r3_lift_supplier_print.zip)** · [업체 전달서](smart_lock_box_r3_lift/print_ready_supplier/업체전달서.html) · [출력 STL 4종](smart_lock_box_r3_lift/print_ready_supplier/STL_print/)
- **[주문 부품리스트·구매 링크](smart_lock_box_r3_lift/PURCHASE_LIST.md)** · [BOM CSV](smart_lock_box_r3_lift/BOM.csv)
- [Blender 편집 모델](smart_lock_box_r3_lift/smart_lock_box_r3_lift.blend) · [GLB 및 애니메이션](smart_lock_box_r3_lift/smart_lock_box_r3_lift.glb)
- [전체 패키지 ZIP](smart_lock_box_r3_lift_package.zip)
- [내부 구동부](smart_lock_box_r3_lift/drawings/03_internal_drive.png) · [가공·조립](smart_lock_box_r3_lift/FABRICATION.md)
- [실행한 검증](smart_lock_box_r3_lift/validation/geometry.json) · [실물 확인표](smart_lock_box_r3_lift/HARDWARE_ACCEPTANCE.md)

모터는 실제 판매 중인 Actuonix PQ12-100-12-S, 기구는 MGN7C·LM6UU·623ZZ 규격을 기준으로 모델링했습니다. R3의 A4적재판·로드셀·잠금·수동 격납 도어를 유지합니다. 자동 승강은 적재 바닥에 적용했습니다.

CAD와 구매·가공 설계 단계이며, 새 승강 제어 펌웨어의 보드 통합·실물 구동·A4 한 장 감지·강도·테미 장착은 미검증입니다. 상세 구매 옵션과 미확인 항목은 부품리스트를 확인하세요.

[기준 R3 원본](smart_lock_box_r3/README.md)은 보존했습니다. R4의 마지막 상태는 Git 커밋 `fa6051f`에 남고 현재 basket에서는 제거했습니다.
