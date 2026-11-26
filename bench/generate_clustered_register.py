#!/usr/bin/env python3
"""Generate a clustered synthetic vendor register for the concentration-risk work.

generate_vendor_register.py wires systems to vendors and services to systems at random across the whole register, so
almost every vendor reaches almost every service and no vendor stands out. This generator keeps the same totals and
CSV format but wires the register the way a bank's usually looks:

- business areas (payments, cards, lending, ...) each have their own systems, services and vendors; a system has
  1-4 vendors, nearly all from its own area, and a service uses systems from its own area;
- a shared platform layer (core banking, ledger, identity, ...) used across areas, a few platform systems far more
  than the rest;
- about half of the systems hosted by one of five hosting providers, the rest in-house;
- hidden fourth parties: a few subcontractors (an SMS aggregator, a payment gateway, a credit bureau feed, ...) that
  many direct vendors rely on without the bank contracting them, plus subcontractors shared within one area;
- some direct vendors declaring that they run on one of the bank's own hosting providers.

So a few vendors carry a large share of the bank and most carry very little, which is what a concentration ranking
has to tell apart. Standard library only; seed 42, so every run writes the same files. All names are fictional
("... Pvt Ltd", domains ending in .example). Output: bench/data/clustered/ (ignored by git). The script ends with a
preview of every vendor's reach, computed here in Python the same way the app walks the register.
"""
import csv
import io
import random
from collections import Counter, deque
from datetime import date, timedelta
from pathlib import Path

SEED = 42
DIRECT_COUNT = 1500
SUBCONTRACTOR_COUNT = 3500
SYSTEM_COUNT = 1200
PLATFORM_SYSTEM_COUNT = 60
SERVICE_COUNT = 400
PLATFORM_VENDOR_COUNT = 60
CORE_BANKING_SYSTEMS = 4            # the first platform systems, all run by the core banking vendor
MODERATE_SHARED_COUNT = 40          # subcontractors shared by 3-15 vendors of one business area
MODERATE_EXTRA_PAIRS = 300
SHARED_MIN, SHARED_MAX = 3, 15
RUNS_ON_HOSTING_SHARE = 0.20       # direct vendors declaring they run on one of the bank's hosting providers
MAX_DEPTH = 10                      # same limit as dependency/DependencyWalk
MAX_ROWS = 2000
MAX_BYTES = 1_000_000
OUTPUT_DIR = Path(__file__).resolve().parent / 'data' / 'clustered'
BASE_DATE = date(2026, 1, 1)

VENDOR_HEADER = 'name,parent_vendor,service_category,service_description,risk_tier,material,data_access,outsourcing_scope,scope_note,email_domain,contract_start,contract_end,last_assessed_on,next_review_due'.split(',')
SYSTEM_HEADER = 'code,name,description,criticality,owner_team,rto_hours,rpo_minutes,vendors,single_point_vendors'.split(',')
SERVICE_HEADER = 'code,name,description,customer_facing,criticality,impact_tolerance_hours,bcp_plan_ref,business_owner,essential_systems,supporting_systems'.split(',')
DEPENDENCY_HEADER = ['vendor', 'depends_on_vendor']
CATEGORIES = 'CLOUD_HOSTING PAYMENTS IDENTITY_VERIFICATION MESSAGING DATA_CENTRE FRAUD_ANALYTICS CORE_BANKING CARD_PROCESSING SECURITY_OPERATIONS CALL_CENTRE'.split()
TIERS = ['CRITICAL', 'HIGH', 'MEDIUM', 'LOW']
PREFIXES = ['Zorvexa', 'Quenlivo', 'Varnyxo', 'Trelvuni', 'Nexqora', 'Fynzelo', 'Orvexiq', 'Kelzuno']
SUFFIXES = ['Talvex', 'Qirnox', 'Zelvani', 'Myrqen', 'Drovixa', 'Pelnivo']

# business area, weight, owner team, usual vendor category, share of customer-facing services
AREAS = [
    ('Retail Payments', 14, 'Payments Operations', 'PAYMENTS', 0.9),
    ('Cards', 10, 'Payments Operations', 'CARD_PROCESSING', 0.9),
    ('Retail Lending', 10, 'Core Systems', 'CORE_BANKING', 0.8),
    ('Corporate Lending', 7, 'Core Systems', 'CORE_BANKING', 0.6),
    ('Treasury', 6, 'Core Systems', 'CORE_BANKING', 0.2),
    ('Trade Finance', 5, 'Core Systems', 'PAYMENTS', 0.6),
    ('Digital Channels', 12, 'Digital Banking', 'CLOUD_HOSTING', 0.95),
    ('Branch and Contact Centre', 9, 'Customer Operations', 'CALL_CENTRE', 0.9),
    ('KYC and Onboarding', 8, 'Customer Operations', 'IDENTITY_VERIFICATION', 0.8),
    ('Fraud and AML', 8, 'Security Engineering', 'FRAUD_ANALYTICS', 0.3),
    ('Wealth and Insurance', 5, 'Digital Banking', 'MESSAGING', 0.8),
    ('Corporate Functions', 6, 'Platform Engineering', 'SECURITY_OPERATIONS', 0.1),
]
PLATFORM = 'Shared Platform'
PLATFORM_NAMES = ['Core Banking', 'Core Banking Batch', 'Core Banking Interfaces', 'Core Banking Reporting',
                  'General Ledger', 'Identity and Access Management', 'Enterprise Service Bus', 'Payment Switch',
                  'Customer Master Data', 'Data Warehouse', 'Hardware Security Modules', 'Network and Firewall',
                  'Email and Collaboration', 'Document Management', 'Batch Scheduler']

# hosting providers the bank contracts directly: label, category, share of systems hosted
HOSTING = [('Public cloud provider A', 'CLOUD_HOSTING', 0.15), ('Public cloud provider B', 'CLOUD_HOSTING', 0.08),
           ('Public cloud provider C', 'CLOUD_HOSTING', 0.04), ('Colocation data centre 1', 'DATA_CENTRE', 0.15),
           ('Colocation data centre 2', 'DATA_CENTRE', 0.08)]

# subcontractors many direct vendors rely on without the bank contracting them: label, category, relying vendors
HIDDEN_SHARED = [('Bulk SMS aggregator', 'MESSAGING', 80, 140), ('Cloud region used by vendors', 'CLOUD_HOSTING', 60, 120),
                 ('Payment gateway', 'PAYMENTS', 40, 80), ('Credit bureau data feed', 'IDENTITY_VERIFICATION', 30, 60),
                 ('Managed security operations centre', 'SECURITY_OPERATIONS', 25, 50),
                 ('Content delivery network', 'CLOUD_HOSTING', 25, 50), ('Email delivery service', 'MESSAGING', 15, 35),
                 ('Card personalisation bureau', 'CARD_PROCESSING', 10, 25)]


def weighted(values, weights):
    return random.choices(values, weights=weights, k=1)[0]


def zipf(n, s=1.0):
    """Weights for a skewed pick: the first item is chosen most, then a long tail."""
    return [1 / (k + 1) ** s for k in range(n)]


def pick_distinct(pool, weights, k):
    chosen = []
    pool, weights = list(pool), list(weights)
    for _ in range(min(k, len(pool))):
        i = random.choices(range(len(pool)), weights=weights, k=1)[0]
        chosen.append(pool.pop(i))
        weights.pop(i)
    return chosen


def allocate(total, areas):
    """Split total across the business areas by weight (largest remainder), every area getting at least one."""
    weight_sum = sum(a[1] for a in areas)
    exact = [total * a[1] / weight_sum for a in areas]
    counts = [max(1, int(x)) for x in exact]
    for i in sorted(range(len(areas)), key=lambda i: exact[i] - int(exact[i]), reverse=True):
        if sum(counts) >= total:
            break
        counts[i] += 1
    return counts


def csv_line(row):
    buffer = io.StringIO(newline='')
    csv.writer(buffer, lineterminator='\r\n', quoting=csv.QUOTE_MINIMAL).writerow(row)
    return buffer.getvalue().encode('utf-8')


def write_chunks(stem, header, groups, stats):
    """Each group starts a new chunk; limits include header bytes."""
    head = csv_line(header)
    index = 0
    for group in groups:
        payload, count = bytearray(head), 0
        for row in group:
            encoded = csv_line(row)
            if count >= MAX_ROWS or len(payload) + len(encoded) > MAX_BYTES:
                index += 1
                path = OUTPUT_DIR / f'{stem}_{index:02d}.csv'
                path.write_bytes(payload)
                stats.append((path.name, count, path.stat().st_size))
                payload, count = bytearray(head), 0
            payload.extend(encoded)
            count += 1
        if count:
            index += 1
            path = OUTPUT_DIR / f'{stem}_{index:02d}.csv'
            path.write_bytes(payload)
            stats.append((path.name, count, path.stat().st_size))


def vendor_row(i, category, description, tier=None, parent=''):
    name = f'{random.choice(PREFIXES)} {random.choice(SUFFIXES)} V{i:05d} Pvt Ltd'
    tier = tier or weighted(TIERS, [10, 30, 40, 20])
    dates = ['', '', '', '']
    if not parent:
        start = BASE_DATE - timedelta(days=random.randint(365, 1800))
        end = BASE_DATE + timedelta(days=random.randint(30, 1095))
        assessed = BASE_DATE - timedelta(days=random.randint(0, 180))
        review = assessed + timedelta(days=random.choice([90, 180, 365]))
        dates = [d.isoformat() for d in (start, end, assessed, review)]
    return [name, parent, category, description, tier,
            weighted(['yes', 'no'], [80, 20] if tier in TIERS[:2] else [30, 70]),
            random.choice(['FINANCIAL', 'CUSTOMER_PII', 'INTERNAL', 'NONE']),
            weighted(['IN_SCOPE', 'EXCLUDED', 'UNDER_REVIEW'], [85, 5, 10]), '',
            f'fictional-v{i:05d}.example', *dates]


def generate_direct_vendors():
    """Hosting providers, the core banking vendor, platform vendors, then vendors of each business area."""
    rows, area_of, n = [], {}, 0

    def add(category, description, area, tier=None):
        nonlocal n
        n += 1
        row = vendor_row(n, category, description, tier)
        rows.append(row)
        area_of[row[0]] = area
        return row[0]

    hosting = [add(cat, label + ' (fictional)', 'HOSTING', 'CRITICAL') for label, cat, _ in HOSTING]
    core = add('CORE_BANKING', 'Core banking platform (fictional)', PLATFORM, 'CRITICAL')
    platform = [add(random.choice(CATEGORIES), 'Shared platform services', PLATFORM) for _ in range(PLATFORM_VENDOR_COUNT)]
    by_area = {}
    for (area, _, _, category, _), count in zip(AREAS, allocate(DIRECT_COUNT - n, AREAS)):
        by_area[area] = []
        for _ in range(count):
            cat = category if random.random() < 0.6 else random.choice(CATEGORIES)
            by_area[area].append(add(cat, f'{area} services', area))
    return rows, area_of, hosting, core, platform, by_area


def generate_systems(hosting, core, platform, by_area):
    rows, area_of_system = [], []
    hosting_weights = [h[2] for h in HOSTING] + [1 - sum(h[2] for h in HOSTING)]
    platform_weights = zipf(len(platform), 0.9)
    # Each area's vendors get a fixed popularity, so a few serve many of the area's systems and most serve one or two.
    area_weights = {a: zipf(len(v), 0.9) for a, v in by_area.items()}
    areas = [PLATFORM] * PLATFORM_SYSTEM_COUNT
    for (area, *_), count in zip(AREAS, allocate(SYSTEM_COUNT - PLATFORM_SYSTEM_COUNT, AREAS)):
        areas += [area] * count
    team_of = {a[0]: a[2] for a in AREAS}
    for i, area in enumerate(areas):
        host = weighted(hosting + [None], hosting_weights)
        if area == PLATFORM:
            name = PLATFORM_NAMES[i] if i < len(PLATFORM_NAMES) else f'Shared Platform System {i + 1:04d}'
            level = 'CRITICAL' if i < len(PLATFORM_NAMES) else weighted(TIERS, [25, 35, 30, 10])
            own = ([core] if i < CORE_BANKING_SYSTEMS else []) + pick_distinct(platform, platform_weights, random.randint(1, 3))
            team = 'Platform Engineering'
        else:
            name = f'{area} System {i + 1:04d}'
            level = weighted(TIERS, [15, 30, 35, 20])
            own = pick_distinct(by_area[area], area_weights[area], random.randint(1, 4))
            if random.random() < 0.1:                       # an occasional vendor from another area
                other = random.choice([a for a in by_area if a != area])
                own += [v for v in pick_distinct(by_area[other], area_weights[other], 1) if v not in own]
            team = team_of[area]
        vendors = ([host] if host else []) + own
        single = []
        if host and random.random() < 0.5:
            single.append(host)
        if i < CORE_BANKING_SYSTEMS:
            single.append(core)
        elif random.random() < 0.3:
            single.append(random.choice(own))
        rows.append([f'SYS-{i + 1:04d}', name, f'Fictional {area.lower()} application', level, team,
                     random.randint(1, 72), random.randint(5, 1440), ';'.join(vendors), ';'.join(single[:2])])
        area_of_system.append(area)
    return rows, area_of_system


def generate_services(systems, area_of_system):
    codes_by_area = {}
    for row, area in zip(systems, area_of_system):
        codes_by_area.setdefault(area, []).append(row[0])
    platform_codes = codes_by_area[PLATFORM]
    platform_weights = zipf(len(platform_codes), 1.1)
    rows, i = [], 0
    for (area, _, team, _, facing_share), count in zip(AREAS, allocate(SERVICE_COUNT, AREAS)):
        own = codes_by_area[area]
        own_weights = zipf(len(own), 0.6)
        for _ in range(count):
            i += 1
            level = weighted(TIERS, [15, 30, 35, 20])
            essential = pick_distinct(own, own_weights, random.randint(2, 4))
            essential += pick_distinct(platform_codes, platform_weights, weighted([0, 1, 2], [15, 55, 30]))
            rest = [(c, w) for c, w in zip(own, own_weights) if c not in essential]
            supporting = pick_distinct([c for c, _ in rest], [w for _, w in rest], random.randint(1, 3))
            if random.random() < 0.2:                       # a supporting system from another area
                other = random.choice([a for a in codes_by_area if a not in (area, PLATFORM)])
                supporting += [c for c in random.sample(codes_by_area[other], 1) if c not in essential + supporting]
            rows.append([f'SVC-{i:04d}', f'{area} Service {i:04d}', f'Fictional {area.lower()} business service',
                         'yes' if random.random() < facing_share else 'no', level,
                         random.randint(1, 4) if level == 'CRITICAL' else random.randint(4, 24),
                         f'BCP-{i:03d}', team, ';'.join(essential), ';'.join(supporting)])
    return rows


def generate_subcontractors(direct, area_of, systems):
    """Every subcontractor has one contracting parent. Vendors serving more systems tend to have more
    subcontractors; hosting providers and the core banking vendor have only a few (each would inherit their reach)."""
    served = Counter(v for r in systems for v in r[7].split(';'))
    names = [r[0] for r in direct]
    weights = [0.5 if area_of[n] == 'HOSTING' or n == direct[len(HOSTING)][0] else (served[n] + 1) ** 0.5
               for n in names]
    rows, n = [], DIRECT_COUNT
    for label, category, _, _ in HIDDEN_SHARED:
        n += 1
        rows.append(vendor_row(n, category, label + ' (fictional)', 'CRITICAL', weighted(names, weights)))
    while len(rows) < SUBCONTRACTOR_COUNT:
        n += 1
        parent = weighted(names, weights)
        rows.append(vendor_row(n, random.choice(CATEGORIES), 'Subcontracted services', None, parent))
    return rows


def generate_dependencies(direct, subs, area_of, hosting):
    pairs = [(r[1], r[0]) for r in subs]                    # contract: parent relies on its subcontractor
    names = [r[0] for r in direct]
    # Hidden fourth parties: many vendors across the register rely on the same subcontractor.
    for row, (_, _, low, high) in zip(subs, HIDDEN_SHARED):
        candidates = [v for v in names if v != row[1] and area_of[v] not in ('HOSTING', PLATFORM)]
        pairs.extend((v, row[0]) for v in random.sample(candidates, random.randint(low, high)))
    # Moderately shared subcontractors, relied on by vendors of the parent's own business area.
    by_area = {}
    for v in names:
        by_area.setdefault(area_of[v], []).append(v)
    shared = random.sample(subs[len(HIDDEN_SHARED):], MODERATE_SHARED_COUNT)
    counts = [SHARED_MIN - 1] * MODERATE_SHARED_COUNT        # the parent already counts as one
    remaining = MODERATE_EXTRA_PAIRS - sum(counts)
    while remaining:
        i = random.choice([i for i, c in enumerate(counts) if c < SHARED_MAX - 1])
        counts[i] += 1
        remaining -= 1
    for row, count in zip(shared, counts):
        pool = [v for v in by_area[area_of[row[1]]] if v != row[1]]
        if len(pool) < count:
            pool = [v for v in names if v != row[1]]
        pairs.extend((v, row[0]) for v in random.sample(pool, count))
    # Direct vendors running on one of the bank's own hosting providers (vendor -> vendor, never back).
    hosting_weights = [h[2] for h in HOSTING]
    for v in names:
        if v not in hosting and random.random() < RUNS_ON_HOSTING_SHARE:
            pairs.append((v, weighted(hosting, hosting_weights)))
    return list(dict.fromkeys(pairs))                      # drop repeats, keep order


def split_cell(value):
    return value.split(';') if value else []


def validate(direct, subs, systems, services, pairs):
    names = {r[0] for r in direct}
    subnames = {r[0] for r in subs}
    assert len(names) == DIRECT_COUNT and len(subnames) == SUBCONTRACTOR_COUNT and not names & subnames
    assert all(not r[1] for r in direct) and all(r[1] in names for r in subs)
    assert all(r[0].endswith(' Pvt Ltd') and r[9].endswith('.example') for r in direct + subs)
    assert all(r[2] in CATEGORIES for r in direct + subs)
    for r in direct + subs:
        if r[10]:
            assert r[10] < r[11] and r[12] < r[13]
    codes = {r[0] for r in systems}
    assert len(codes) == SYSTEM_COUNT and len({r[0] for r in services}) == SERVICE_COUNT
    for r in systems:
        v, s = split_cell(r[7]), split_cell(r[8])
        assert v and len(v) == len(set(v)) and set(v) <= names and set(s) <= set(v) and len(s) <= 2
    for r in services:
        a, b = split_cell(r[8]), split_cell(r[9])
        assert a and b and not set(a) & set(b) and len(set(a + b)) == len(a + b) and set(a + b) <= codes
    everyone = names | subnames
    assert len(pairs) == len(set(pairs)) and all(a in everyone and b in everyone and a != b for a, b in pairs)
    assert {(r[1], r[0]) for r in subs} <= set(pairs)
    assert not any(a in subnames for a, _ in pairs), 'subcontractors rely on nothing, so the register has no cycles'


def preview(direct, subs, systems, services, pairs):
    """Every vendor's reach, walked like the app does: up through the vendors relying on it, then to their systems
    and on to the services using those systems."""
    relying = {}
    for a, b in pairs:
        relying.setdefault(b, []).append(a)
    systems_of = {}
    for i, r in enumerate(systems):
        for v in split_cell(r[7]):
            systems_of.setdefault(v, set()).add(i)
    services_of = {}
    for j, r in enumerate(services):
        for c in split_cell(r[8]) + split_cell(r[9]):
            services_of.setdefault(c, set()).add(j)
    code = [r[0] for r in systems]
    critical = {j for j, r in enumerate(services) if r[4] == 'CRITICAL'}
    parent = {r[0]: r[1] for r in subs}
    reach = []
    for v in [r[0] for r in direct + subs]:
        seen, queue = {v: 0}, deque([v])
        while queue:
            x = queue.popleft()
            if seen[x] >= MAX_DEPTH:
                continue
            for y in relying.get(x, []):
                if y not in seen:
                    seen[y] = seen[x] + 1
                    queue.append(y)
        sys_ids = set().union(*(systems_of.get(x, set()) for x in seen))
        svc_ids = set().union(*(services_of.get(code[i], set()) for i in sys_ids))
        reach.append((len(svc_ids), len(svc_ids & critical), len(sys_ids), len(seen) - 1, v, v in parent))
    reach.sort(key=lambda t: (-t[0], -t[1], t[4]))
    shares = sorted(t[0] / SERVICE_COUNT for t in reach)

    def pct(p):
        return shares[min(len(shares) - 1, int(p * len(shares)))]

    print(f'\nReach of all {len(reach):,d} vendors (share of the {SERVICE_COUNT} business services they reach):')
    print(f'median {pct(0.5):.1%}, 90th percentile {pct(0.9):.1%}, 99th percentile {pct(0.99):.1%}, max {shares[-1]:.1%}')
    print(f'vendors reaching no service: {sum(1 for s in shares if s == 0):,d}; above 25%: '
          f'{sum(1 for s in shares if s > 0.25)}; above 50%: {sum(1 for s in shares if s > 0.5)}')
    print(f'\nTop 15 by services reached ({len(critical)} critical services):')
    print(f'{"vendor":34s} {"kind":12s} {"relying":>7s} {"systems":>7s} {"services":>8s} {"critical":>8s}')
    for svc, crit, sys_count, rel, v, is_sub in reach[:15]:
        print(f'{v:34s} {"4th party" if is_sub else "direct":12s} {rel:7d} {sys_count:7d} {svc:8d} {crit:8d}')


def main():
    random.seed(SEED)
    direct, area_of, hosting, core, platform, by_area = generate_direct_vendors()
    systems, area_of_system = generate_systems(hosting, core, platform, by_area)
    services = generate_services(systems, area_of_system)
    subs = generate_subcontractors(direct, area_of, systems)
    pairs = generate_dependencies(direct, subs, area_of, hosting)
    validate(direct, subs, systems, services, pairs)

    OUTPUT_DIR.mkdir(parents=True, exist_ok=True)
    stats = []
    write_chunks('vendors', VENDOR_HEADER, [direct, subs], stats)
    write_chunks('systems', SYSTEM_HEADER, [systems], stats)
    write_chunks('services', SERVICE_HEADER, [services], stats)
    path = OUTPUT_DIR / 'vendor_dependencies.csv'
    path.write_bytes(csv_line(DEPENDENCY_HEADER) + b''.join(csv_line(r) for r in pairs))
    stats.append((path.name, len(pairs), path.stat().st_size))
    print(f'Clustered register written to {OUTPUT_DIR}')
    print('File counts (data rows exclude header; bytes include header):')
    for name, rows, size in stats:
        print(f'{name:28s} {rows:6,d} rows {size:10,d} bytes')
        if name != path.name:
            assert rows <= MAX_ROWS and size <= MAX_BYTES

    kinds = Counter()
    names = {r[0] for r in direct}
    parent_pairs = {(r[1], r[0]) for r in subs}
    for a, b in pairs:
        kinds['contract (parent -> subcontractor)' if (a, b) in parent_pairs
              else 'vendor -> bank hosting provider' if b in names else 'declared shared subcontractor'] += 1
    print('\nVendor dependency edges:')
    for k, n in kinds.items():
        print(f'  {k}: {n:,d}')
    print('System -> vendor links:', sum(len(split_cell(r[7])) for r in systems))
    print('Service -> essential system:', sum(len(split_cell(r[8])) for r in services))
    print('Service -> supporting system:', sum(len(split_cell(r[9])) for r in services))
    preview(direct, subs, systems, services, pairs)
    print('\nValidation passed.')


if __name__ == '__main__':
    main()
