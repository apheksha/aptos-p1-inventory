-- SKUs marked hot (e.g. before a flash sale) go through the per-SKU batching queue.
ALTER TABLE skus ADD COLUMN hot boolean NOT NULL DEFAULT false;
