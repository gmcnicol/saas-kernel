"""Required external checks. Keep the expected results independent of the reports under test."""

from pathlib import Path

# These synthetic pins belong to the external test driver, never the candidate Maven module.
PROFILES = {
    'filing-alias/1.0': '9088e88d10ddaa4cb654ca1c3de6c335dffeb367138b3e422fb925df734fd6f0',
    'workflows/1.2': '579542af31d3d0db68fbd10ea55046a8c6f8ccd31d315202c82afd63b47e4cb9',
    'workflows/1.0': '10d0329d9709d4edc0fac929fedb6f01bf17ad1b93a096847e5b0ef05f9ab4c8',
    'workflows/1.1': '6d707321fc17fb23ad89b0109cbb3a9368e7efd4eef3ca5f663ca2b392af3895',
    'filing/1.0': 'c9bef5c0929559aeb85b55ef950fb91ff9cca3ba610698bad68f6d4d594bc83e',
    'filing/1.1': '18315e384f09aa9ca81925514e7bb4731de65350d2f054aaf206133db5b385d3',
    'project/1.0': '157a62365aaf4f44a2c98805f0772909b70a882f460df7c7669591056da6f53c',
    'crm/1.0': '2222709fb962560c958144fc2e8cf14e8a2b3cce174c0c897c47180addd3c20f',
}


def review(name):
    if name == 'crm':
        key = 'crm/1.0'
    elif name in ('project', 'history', 'remodelled') or name.startswith('dependency-'):
        key = 'project/1.0'
    elif name == 'profile-wrong-application':
        key = 'crm/1.0'
    elif name in ('greenfield', 'profile-before-parcel'):
        key = 'workflows/1.0'
    elif name in ('extra-route', 'extra-proven'):
        key = 'filing-alias/1.0'
    elif name in ('multi-workflow', 'multi-unproved', 'multi-cross-scope', 'history-tamper'):
        key = 'workflows/1.2'
    elif name == 'profile-upgrade':
        key = 'filing/1.1'
    else:
        key = 'filing/1.0'
    return Path(__file__).resolve().parents[1] / 'qualification/profiles' / key, PROFILES[key]


def review_environment(env, name, enabled):
    for key in ('KERNEL_CONFORMANCE_REVIEW', 'KERNEL_CONFORMANCE_APPROVAL_SHA256',
                'KERNEL_CONFORMANCE_FIXTURE_SHA256', 'KERNEL_CONFORMANCE_ADMISSION_RUN'):
        env.pop(key, None)
    if enabled and name != 'profile-missing':
        path, pin = review(name)
        env.update(KERNEL_CONFORMANCE_REVIEW=str(path),
                   KERNEL_CONFORMANCE_FIXTURE_SHA256='0' * 64 if name == 'profile-unapproved' else pin)
    return env


ORDINARY = 128
ENABLED = 135
CASES = {
    'adoption': ('disabled', '', 5),
    'baseline': ('pass', '', ENABLED),
    'package-second-main': ('pass', '', ENABLED),
    'package-non-entry': ('fail', 'SK008', 0),
    'package-other-main': ('fail', 'SK008', 0),
    'incremental-disabled': ('disabled', '', ORDINARY),
    'presentation': ('pass', '', ENABLED),
    'remodelled': ('pass', '', ENABLED + 1),
    'crm': ('fail', 'SK002', 227),
    'profile-upgrade': ('pass', '', ENABLED),
    'greenfield': ('pass', '', ENABLED),
    'multi-workflow': ('pass', '', ENABLED),
    'history-tamper': ('rejected', 'SK007', ENABLED - 1),
    'multi-unproved': ('fail', 'SK009', ENABLED),
    'multi-cross-scope': ('fail', 'SK002', ENABLED),
    'profile-before-parcel': ('rejected', 'SK007', 0),
    'profile-missing': ('rejected', 'SK007', 0),
    'profile-unapproved': ('rejected', 'SK007', 0),
    'profile-modified': ('rejected', 'SK007', 0),
    'profile-wrong-application': ('rejected', 'SK007', 0),
    'profile-obsolete': ('rejected', 'SK007', 0),
    'wrong-transition': ('rejected', 'SK009', ENABLED - 1),
    'missing-goal': ('rejected', 'SK009', 0),
    'skipped': ('fail', 'SK009', 0),
    'stale': ('fail', 'SK009', 0),
    'mismatched-hash': ('fail', 'SK008', 0),
    'mismatched-hash-false': ('disabled', '', ORDINARY),
    'wrong-runtime': ('fail', 'SK008', 0),
    'wrong-generator': ('fail', 'SK008', 0),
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
    'package-non-entry': ('Start-Class', 'LedgerlingPresentation', 'public static void main(String[])'),
    'package-other-main': ('Start-Class', 'expected=io.github.gmcnicol.ledgerling.LedgerlingApplication',
                           'actual=io.github.gmcnicol.ledgerling.OtherLauncher'),
    'history-tamper': ('invalid historical rows for V1', 'restore the pinned synthetic predecessor'),
    'multi-cross-scope': ('packProjector', 'writes ledger_filing_change', 'PROJECTOR', 'isolate the canonical mutation'),
    'multi-unproved': ('mismatched JUnit evidence', 'ShippingActions.ship', 'accept-worker'),
    'profile-before-parcel': ('profile=workflows', 'observed=cd5383b3', 'independently pinned profile'),
    'profile-missing': ('ledgerling', 'missing-or-ambiguous', 'independently pinned profile'),
    'profile-unapproved': ('ledgerling', 'expected=' + '0' * 64, 'independently pinned profile'),
    'profile-modified': ('ledgerling', 'profile=filing', 'independently pinned profile'),
    'profile-wrong-application': ('ledgerling', 'keep-in-touch-crm', 'independently pinned profile'),
    'profile-obsolete': ('ledgerling', 'profile=filing', 'observed=57caa4b0', 'independently pinned profile'),
    'wrong-transition': ('wrong projected row', 'POST /presentation/intents/', 'check handler'),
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
    'second-owner': ('public.ledger_record.reference', 'retain one canonical value'),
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

# Only post-test archive mutations share a control. Source changes require a fresh lifecycle.
PACKAGE_CONTROLS = {'package-non-entry': 'baseline', 'package-other-main': 'package-second-main'}
for name, target in (
    ('changed', 'spring-jdbc'), ('removed', 'spring-jdbc'), ('added', 'unexpected.jar'),
    ('renamed', 'spring-jdbc'), ('duplicate', 'spring-jdbc'), ('policy', 'policies.cedar'),
    ('index', 'semantic-index.properties'), ('resource', 'application.properties'),
):
    CASES['package-' + name] = ('fail', 'SK008', 0)
    REQUIRED_DETAILS['package-' + name] = (target,)
    PACKAGE_CONTROLS['package-' + name] = 'baseline'

PIN_PROBES = {'mismatched-hash': 'saas-kernel-acceptance-contract', 'wrong-runtime': 'saas-kernel',
              'wrong-generator': 'saas-kernel-taxi-generator'}
PROBE_CONTROLS = {**PACKAGE_CONTROLS, **dict.fromkeys(PIN_PROBES, 'baseline')}

# Keep incremental reruns, packaging controls and projector comparisons in their original workspaces.
SHARDS = {
    'controls': {'adoption', 'baseline', 'incremental-disabled', 'package-second-main', 'presentation',
                 'stale', 'skipped', 'crm', 'mismatched-hash-false', 'missing-goal', *PROBE_CONTROLS},
    'projects': {'remodelled', 'dependency-positive', 'project', 'history', 'dependency-project',
                 'dependency-history', 'project-omitted', 'history-false', 'dependency-project-omitted'},
    'workflows': {'profile-upgrade', 'greenfield', 'multi-workflow', 'history-tamper', 'multi-unproved',
                  'multi-cross-scope', 'migration-tamper', 'second-owner', 'profile-before-parcel', 'profile-missing',
                  'profile-unapproved', 'profile-modified', 'profile-wrong-application', 'profile-obsolete'},
    'operations': {'direct-projector', 'eligibility', 'unresolved', 'extra-route', 'extra-proven',
                   'denial-body', 'denial-header', 'wrong-transition'},
    'disclosure': {'logging', 'logging-false', 'logging-omitted', 'second-output', 'second-output-false',
                   'second-output-omitted', 'project-false', 'history-omitted', 'dependency-project-false',
                   'dependency-history-omitted', 'dependency-history-false'},
}


def check_inventories(directory):
    """Compare across runners only after every case has supplied its own fresh test results."""
    def names(case):
        return (directory / case / 'cases.txt').read_text().splitlines()

    baseline = names('baseline')
    for name, (status, _, tests) in CASES.items():
        if not tests or name in ('adoption', 'crm') or status == 'rejected':
            continue
        wanted = baseline
        if name.startswith(('project', 'history', 'dependency-')) or name == 'remodelled':
            wanted = [n.replace('Filing', 'Project') for n in baseline]
            wanted.append('io.github.gmcnicol.ledgerling.TypedWorkflowTests.approvesProjectAndStartsDeliveryWithSharedHistory')
        if status == 'disabled':
            wanted = [n for n in wanted if not n.startswith('io.github.gmcnicol.ledgerling.StorageLifecycleTests.')]
        if sorted(names(name)) != sorted(wanted):
            raise ValueError(f'{name}: passing test cases differ from expected baseline')
