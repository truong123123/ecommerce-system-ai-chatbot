-- Tách riêng ALTER TYPE sang migration độc lập để tránh lỗi PostgreSQL
-- "unsafe use of new value of enum type order_status" khi V5 tham chiếu 'fulfillment_hold'.
ALTER TYPE public.order_status ADD VALUE IF NOT EXISTS 'fulfillment_hold';
