-- 환불 사유(설계 6.2 환불 요청의 reason). 선택값이다. 승인 통제(PAY-10)와 백오피스 결제 상세에서 본다.
ALTER TABLE refund ADD COLUMN reason VARCHAR(200) NULL AFTER to_address;
