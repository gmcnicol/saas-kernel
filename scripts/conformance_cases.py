"""Required external checks. Keep the expected results independent of the reports under test."""

ORDINARY = 124
ENABLED = 131
CASES = {
    'adoption': ('disabled', '', 5),
    'baseline': ('pass', '', ENABLED),
    'incremental-disabled': ('disabled', '', ORDINARY),
    'presentation': ('pass', '', ENABLED),
    'remodelled': ('pass', '', ENABLED + 1),
    'crm': ('fail', 'SK002', 223),
    'missing-goal': ('rejected', 'SK009', 0),
    'skipped': ('fail', 'SK009', 0),
    'stale': ('fail', 'SK009', 0),
    'mismatched-hash': ('fail', 'SK008', ENABLED),
    'mismatched-hash-false': ('disabled', '', ORDINARY),
    'wrong-runtime': ('fail', 'SK008', ENABLED),
    'wrong-generator': ('fail', 'SK008', ENABLED),
    'dependency-positive': ('pass', '', ENABLED + 1),
    'direct-projector': ('fail', 'SK001', ENABLED),
    'eligibility': ('fail', 'SK004', ENABLED),
    'unresolved': ('fail', 'SK006', ENABLED),
    'second-owner': ('rejected', 'SK005', ENABLED),
    'extra-route': ('fail', 'SK009', ENABLED),
    'extra-proven': ('pass', '', ENABLED),
    'denial-body': ('rejected', 'SK009', ENABLED - 1),
    'denial-header': ('rejected', 'SK009', ENABLED - 1),
    'migration-tamper': ('rejected', 'SK007', ENABLED - 1),
}
REQUIRED_DETAILS = {
    'crm': ('CrmContactQueries', 'crm_contact', 'crm_contact_engagement_projection', 'SK003', 'contacts return'),
    'missing-goal': ('bind', 'conformance to verify'),
    'skipped': ('contract',),
    'stale': ('contract',),
    'mismatched-hash': ('saas-kernel-acceptance-contract:',),
    'wrong-runtime': ('saas-kernel:',),
    'wrong-generator': ('saas-kernel-taxi-generator:',),
    'direct-projector': ('ExtraOperation.bypass', 'TypedEventProjector.project', 'use Kernel evaluation'),
    'eligibility': ('ExtraOperation.decide', 'TypedApplicabilityPolicy.isApplicable', 'use Kernel evaluation'),
    'unresolved': ('ExtraOperation.run', 'Runnable.run', 'bind an inspected implementation'),
    'second-owner': ('parallel_copy.encoded', 'retain one canonical value'),
    'extra-route': ('GET /presentation/extra',),
    'denial-body': ('denial', 'body'),
    'denial-header': ('unexpected response header',),
    'migration-tamper': ('V2__create_filing_projection.sql', 'restore'),
}
for name, owner, table in (
    ('project', 'DirectProject.create', 'project'), ('history', 'DirectHistory.append', 'shared_history'),
    ('dependency-project', 'ActionHelper.extra', 'project'), ('dependency-history', 'ActionHelper.extra', 'shared_history'),
):
    CASES[name] = ('fail', 'SK002', ENABLED + 1)
    REQUIRED_DETAILS[name] = (owner, 'JdbcTemplate.update', 'writes ' + table, 'use Kernel execution')
    for suffix in ('-omitted', '-false'):
        CASES[name + suffix] = ('disabled', '', ORDINARY + 1)
for name in ('logging', 'second-output'):
    CASES[name] = ('fail', 'SK003', ENABLED)
    REQUIRED_DETAILS[name] = ('JdbcTemplate.queryForObject', 'Logger.log', 'release')
    for suffix in ('-omitted', '-false'):
        CASES[name + suffix] = ('disabled', '', ORDINARY)
for name, target in (
    ('changed', 'spring-jdbc'), ('removed', 'spring-jdbc'), ('added', 'unexpected.jar'),
    ('renamed', 'spring-jdbc'), ('duplicate', 'spring-jdbc'), ('policy', 'policies.cedar'),
    ('index', 'semantic-index.properties'), ('resource', 'application.properties'),
):
    CASES['package-' + name] = ('fail', 'SK008', ENABLED)
    REQUIRED_DETAILS['package-' + name] = (target,)
