-- ============================================================================
-- SCRIPT KIỂM TOÁN, PHÂN LOẠI, BACKFILL CÓ ĐIỀU KIỆN & ROLLBACK ĐƠN HÀNG CŨ
-- KHÔNG được chạy tự động bởi Flyway. Vận hành viên tự chạy từng bước.
-- ============================================================================

-- ============================================================================
-- BƯỚC 1: KIỂM TOÁN CHỈ ĐỌC (aggregate trước khi JOIN tránh nhân đôi)
-- ============================================================================
WITH items_by_order AS (
    SELECT order_id,
           COALESCE(SUM((quantity)::numeric * unit_price), 0) AS items_subtotal
    FROM public.order_items
    GROUP BY order_id
),
txn_by_order AS (
    SELECT order_id,
           COUNT(*) AS txn_count,
           MAX(amount) FILTER (WHERE status = 'SUCCESS') AS success_txn_amount,
           MAX(amount) AS latest_txn_amount
    FROM public.payment_transactions
    GROUP BY order_id
)
SELECT o.order_id,
       o.order_code,
       o.status,
       o.payment_method,
       o.coupon_id,
       COALESCE(i.items_subtotal, 0) AS items_subtotal,
       o.subtotal,
       o.discount_amount,
       o.voucher_discount,
       o.shipping_fee,
       o.total_amount,
       GREATEST(COALESCE(i.items_subtotal, 0) - o.discount_amount - o.voucher_discount + o.shipping_fee, 0) AS expected_total,
       COALESCE(t.success_txn_amount, t.latest_txn_amount) AS txn_amount,
       t.txn_count,
       EXISTS (SELECT 1 FROM public.voucher_usage vu WHERE vu.order_id = o.order_id) AS has_voucher_usage
FROM public.orders o
LEFT JOIN items_by_order i ON i.order_id = o.order_id
LEFT JOIN txn_by_order t ON t.order_id = o.order_id
ORDER BY o.order_id DESC;

-- ============================================================================
-- BƯỚC 2 & 3: BÁO CÁO ĐƠN LỆCH & PHÂN LOẠI NGUYÊN NHÂN (CHỈ ĐỌC)
-- ============================================================================
WITH items_by_order AS (
    SELECT order_id,
           COALESCE(SUM((quantity)::numeric * unit_price), 0) AS items_subtotal
    FROM public.order_items
    GROUP BY order_id
),
txn_by_order AS (
    SELECT order_id,
           MAX(amount) FILTER (WHERE status = 'SUCCESS') AS success_txn_amount,
           (ARRAY_AGG(amount ORDER BY id DESC))[1] AS latest_txn_amount
    FROM public.payment_transactions
    GROUP BY order_id
),
classified AS (
    SELECT o.order_id,
           o.order_code,
           o.status,
           o.payment_method,
           o.coupon_id,
           COALESCE(i.items_subtotal, 0) AS items_subtotal,
           o.discount_amount,
           o.voucher_discount,
           o.shipping_fee,
           o.total_amount,
           COALESCE(t.success_txn_amount, t.latest_txn_amount) AS txn_amount,
           EXISTS (SELECT 1 FROM public.voucher_usage vu WHERE vu.order_id = o.order_id) AS has_voucher_usage,
           CASE
               WHEN o.status IN ('cancelled', 'returned', 'expired')
                   THEN 'CANCELLED_OR_RETURNED'
               WHEN o.discount_amount > 0
                    AND COALESCE(t.success_txn_amount, t.latest_txn_amount) IS NOT NULL
                    AND COALESCE(t.success_txn_amount, t.latest_txn_amount) =
                        GREATEST(COALESCE(i.items_subtotal, 0) - o.voucher_discount + o.shipping_fee, 0)
                    AND o.total_amount <> COALESCE(t.success_txn_amount, t.latest_txn_amount)
                   THEN 'NEW_CHECKOUT_DIRECT_DISCOUNT'
               WHEN NOT EXISTS (SELECT 1 FROM public.voucher_usage vu WHERE vu.order_id = o.order_id)
                    AND o.coupon_id IS NOT NULL
                    AND o.voucher_discount = 0
                    AND o.discount_amount > 0
                   THEN 'LEGACY_CART_VOUCHER_IN_DISCOUNT'
               WHEN o.payment_method = 'VNPAY'
                    AND COALESCE(t.success_txn_amount, t.latest_txn_amount) IS NOT NULL
                    AND o.total_amount <> COALESCE(t.success_txn_amount, t.latest_txn_amount)
                   THEN 'VNPAY_AMOUNT_MISMATCH'
               WHEN o.total_amount <> GREATEST(COALESCE(i.items_subtotal, 0) - o.discount_amount - o.voucher_discount + o.shipping_fee, 0)
                   THEN 'MANUAL_REVIEW_REQUIRED'
               ELSE 'CONSISTENT'
           END AS category
    FROM public.orders o
    LEFT JOIN items_by_order i ON i.order_id = o.order_id
    LEFT JOIN txn_by_order t ON t.order_id = o.order_id
)
SELECT category, COUNT(*) AS order_count
FROM classified
GROUP BY category
ORDER BY category;

-- ============================================================================
-- BƯỚC 4: BACKFILL CÓ ĐIỀU KIỆN, LƯU SNAPSHOT & AUDIT LOG (MẶC ĐỊNH ROLLBACK)
-- Lưu ý: Chỉ chạy sau khi migration V5 đã áp dụng và đã duyệt danh sách Bước 2-3.
-- Đổi ROLLBACK; thành COMMIT; CHỈ SAU KHI kiểm tra kết quả dry-run.
-- ============================================================================
/*
CREATE TABLE IF NOT EXISTS public.orders_backfill_backup (
    batch_id character varying(64) NOT NULL,
    order_id bigint NOT NULL,
    category character varying(60) NOT NULL,
    old_subtotal numeric(14,2) NOT NULL,
    old_discount_amount numeric(14,2) NOT NULL,
    old_voucher_discount numeric(14,2) NOT NULL,
    old_shipping_fee numeric(14,2) NOT NULL,
    old_total_amount numeric(14,2) NOT NULL,
    backed_up_at timestamp with time zone NOT NULL DEFAULT now(),
    restored_at timestamp with time zone,
    PRIMARY KEY (batch_id, order_id)
);

BEGIN;

WITH batch AS (
    SELECT 'LEGACY_FIX_20261227_01'::varchar(64) AS batch_id
),
items_by_order AS (
    SELECT order_id,
           COALESCE(SUM((quantity)::numeric * unit_price), 0) AS items_subtotal
    FROM public.order_items
    GROUP BY order_id
),
txn_by_order AS (
    SELECT order_id,
           MAX(amount) FILTER (WHERE status = 'SUCCESS') AS success_txn_amount,
           (ARRAY_AGG(amount ORDER BY id DESC))[1] AS latest_txn_amount
    FROM public.payment_transactions
    GROUP BY order_id
),
targets AS (
    SELECT o.order_id,
           o.subtotal,
           o.discount_amount,
           o.voucher_discount,
           o.shipping_fee,
           o.total_amount,
           CASE
               WHEN o.status NOT IN ('cancelled', 'returned', 'expired')
                    AND o.discount_amount > 0
                    AND COALESCE(t.success_txn_amount, t.latest_txn_amount) =
                        GREATEST(COALESCE(i.items_subtotal, 0) - o.voucher_discount + o.shipping_fee, 0)
                    AND o.total_amount <> COALESCE(t.success_txn_amount, t.latest_txn_amount)
                   THEN 'NEW_CHECKOUT_DIRECT_DISCOUNT'
               WHEN o.status NOT IN ('cancelled', 'returned', 'expired')
                    AND NOT EXISTS (SELECT 1 FROM public.voucher_usage vu WHERE vu.order_id = o.order_id)
                    AND o.coupon_id IS NOT NULL
                    AND o.voucher_discount = 0
                    AND o.discount_amount > 0
                   THEN 'LEGACY_CART_VOUCHER_IN_DISCOUNT'
               ELSE NULL
           END AS category
    FROM public.orders o
    LEFT JOIN items_by_order i ON i.order_id = o.order_id
    LEFT JOIN txn_by_order t ON t.order_id = o.order_id
),
eligible AS (
    SELECT * FROM targets WHERE category IS NOT NULL
),
backed_up AS (
    INSERT INTO public.orders_backfill_backup (
        batch_id, order_id, category,
        old_subtotal, old_discount_amount, old_voucher_discount, old_shipping_fee, old_total_amount
    )
    SELECT b.batch_id, e.order_id, e.category,
           e.subtotal, e.discount_amount, e.voucher_discount, e.shipping_fee, e.total_amount
    FROM eligible e CROSS JOIN batch b
    RETURNING batch_id, order_id, category, old_subtotal, old_discount_amount, old_voucher_discount, old_shipping_fee, old_total_amount
),
updated AS (
    UPDATE public.orders o
    SET discount_amount  = 0,
        voucher_discount = CASE
            WHEN bk.category = 'LEGACY_CART_VOUCHER_IN_DISCOUNT' THEN bk.old_discount_amount
            ELSE o.voucher_discount
        END
    FROM backed_up bk
    WHERE o.order_id = bk.order_id
    RETURNING o.order_id, o.subtotal, o.discount_amount, o.voucher_discount, o.shipping_fee, o.total_amount, bk.batch_id, bk.category,
              bk.old_subtotal, bk.old_discount_amount, bk.old_voucher_discount, bk.old_shipping_fee, bk.old_total_amount
)
INSERT INTO public.audit_logs (staff_id, table_name, record_id, action, old_data, new_data)
SELECT NULL,
       'orders',
       u.order_id::text,
       'UPDATE',
       jsonb_build_object(
           'batch_id', u.batch_id,
           'category', u.category,
           'subtotal', u.old_subtotal,
           'discount_amount', u.old_discount_amount,
           'voucher_discount', u.old_voucher_discount,
           'shipping_fee', u.old_shipping_fee,
           'total_amount', u.old_total_amount
       ),
       jsonb_build_object(
           'batch_id', u.batch_id,
           'category', u.category,
           'subtotal', u.subtotal,
           'discount_amount', u.discount_amount,
           'voucher_discount', u.voucher_discount,
           'shipping_fee', u.shipping_fee,
           'total_amount', u.total_amount
       )
FROM updated u;

-- Xem trước số dòng đã sửa trong transaction dry-run:
SELECT * FROM public.orders_backfill_backup WHERE batch_id = 'LEGACY_FIX_20261227_01';

-- Đổi thành COMMIT; sau khi đã đối chiếu kỹ kết quả:
ROLLBACK;
*/

-- ============================================================================
-- BƯỚC 5: ROLLBACK DỮ LIỆU TỪ BẢNG BACKUP (khi cần hoàn tác batch đã commit)
-- ============================================================================
/*
BEGIN;

WITH restored AS (
    UPDATE public.orders o
    SET subtotal         = bk.old_subtotal,
        discount_amount  = bk.old_discount_amount,
        voucher_discount = bk.old_voucher_discount,
        shipping_fee     = bk.old_shipping_fee
        -- trigger trg_orders_sync_total sẽ tính lại total_amount (hoặc gán trực tiếp nếu disable trigger trong maintenance)
    FROM public.orders_backfill_backup bk
    WHERE bk.batch_id = 'LEGACY_FIX_20261227_01'
      AND bk.restored_at IS NULL
      AND o.order_id = bk.order_id
    RETURNING o.order_id, bk.batch_id, bk.old_total_amount, o.total_amount AS restored_total_amount
),
marked AS (
    UPDATE public.orders_backfill_backup bk
    SET restored_at = now()
    FROM restored r
    WHERE bk.batch_id = r.batch_id AND bk.order_id = r.order_id
    RETURNING bk.order_id, bk.batch_id
)
INSERT INTO public.audit_logs (staff_id, table_name, record_id, action, old_data, new_data)
SELECT NULL,
       'orders',
       r.order_id::text,
       'UPDATE',
       jsonb_build_object('batch_id', r.batch_id, 'event', 'BACKFILL_ROLLBACK_BEFORE'),
       jsonb_build_object('batch_id', r.batch_id, 'event', 'BACKFILL_ROLLBACK_AFTER',
                          'old_total_amount', r.old_total_amount, 'restored_total_amount', r.restored_total_amount)
FROM restored r;

ROLLBACK; -- Đổi thành COMMIT; khi chắc chắn muốn hoàn tác
*/
