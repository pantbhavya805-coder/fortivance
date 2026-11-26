-- V10: vendor-to-vendor dependencies as edges, so one subcontractor can serve several vendors (concentration risk).
--
-- vendors.parent_vendor_id stays: it records the vendor a subcontractor is contracted under (fourth-party status,
-- incident matching, the import's parent rule). Every parent link is also an edge here (source CONTRACT), kept in
-- sync by the register import. Extra shared dependencies are edges with source DECLARED.
-- The impact trace, the dependency graph and the profile's subcontractor lists read this table.

CREATE TABLE vendor_dependencies (
    vendor_id             BIGINT NOT NULL,                 -- the vendor that relies on ...
    depends_on_vendor_id  BIGINT NOT NULL,                 -- ... this vendor (usually a subcontractor)
    source                VARCHAR(20) NOT NULL DEFAULT 'DECLARED',
    service_description   VARCHAR(255),
    disclosed_in_contract BOOLEAN NOT NULL DEFAULT FALSE,
    created_at            TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (vendor_id, depends_on_vendor_id),
    KEY idx_vd_depends_on (depends_on_vendor_id),            -- impact walks from a failed vendor to those relying on it
    CONSTRAINT fk_vd_vendor     FOREIGN KEY (vendor_id)            REFERENCES vendors(id),
    CONSTRAINT fk_vd_depends_on FOREIGN KEY (depends_on_vendor_id) REFERENCES vendors(id),
    CONSTRAINT chk_vd_not_self  CHECK (vendor_id <> depends_on_vendor_id),
    CONSTRAINT chk_vd_source    CHECK (source IN ('CONTRACT', 'DECLARED'))
);

-- Every existing parent link becomes a CONTRACT edge (parent relies on its subcontractor).
-- disclosed_in_contract stays FALSE: a recorded parent link does not show the contract discloses it.
INSERT INTO vendor_dependencies (vendor_id, depends_on_vendor_id, source)
SELECT parent_vendor_id, id, 'CONTRACT'
FROM vendors
WHERE parent_vendor_id IS NOT NULL;
