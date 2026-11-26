package com.fortivance.vendor;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;

public interface VendorRepository extends JpaRepository<Vendor, Long>, JpaSpecificationExecutor<Vendor> {
    List<Vendor> findByParentIsNull();

    /** Vendors this vendor relies on (its subcontractors, contracted or declared). */
    @Query(value = "SELECT v.* FROM vendors v JOIN vendor_dependencies d ON d.depends_on_vendor_id = v.id "
            + "WHERE d.vendor_id = :id ORDER BY v.id", nativeQuery = true)
    List<Vendor> findDependenciesOf(@Param("id") Long id);

    /** Vendors that rely on this vendor: more than one means a shared (concentrated) dependency. */
    @Query(value = "SELECT v.* FROM vendors v JOIN vendor_dependencies d ON d.vendor_id = v.id "
            + "WHERE d.depends_on_vendor_id = :id ORDER BY v.name, v.id", nativeQuery = true)
    List<Vendor> findVendorsRelyingOn(@Param("id") Long id);
}
